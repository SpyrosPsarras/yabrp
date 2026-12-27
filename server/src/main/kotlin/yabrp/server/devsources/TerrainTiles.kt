package yabrp.server.devsources

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import yabrp.server.google.orFail
import yabrp.server.planner.ElevationSource
import yabrp.server.planner.LatLon
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.FileTime
import javax.imageio.ImageIO
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.math.PI
import kotlin.math.asinh
import kotlin.math.floor
import kotlin.math.tan

private const val NAME = "Terrain Tiles"

/** A pixel is 38 m at 60° north and 60 m at 38°. One tile covers about 10 km of road and has about 120 kB. */
private const val ZOOM = 11
private const val TILE = 256
private const val AT_ONCE = 16
private const val TRIES = 2

/** About 4,000 tiles. */
private const val FOLDER_BYTES = 500_000_000L

/** The lowest roads of Europe are at -7 m. Deeper is the sea floor under a bridge, a ferry or the coast. */
// shortcut: wrong for the roads at the Dead Sea. Upgrade when someone plans there.
private const val LOWEST_ROAD_M = -10.0

/**
 * Heights of the bare ground from the Terrain Tiles on AWS Open Data, without a key or a daily limit. Only the tiles along a road
 * are loaded, and they stay in [folder] until it is full.
 * https://registry.opendata.aws/terrain-tiles/
 */
class TerrainTiles(private val http: HttpClient, private val folder: Path? = null, private val folderBytes: Long = FOLDER_BYTES) : ElevationSource {
    // The whole list that the providers ask for.
    override val credit = "Heights: Terrain Tiles by Mapzen on AWS Open Data. ArcticDEM terrain data DEM(s) were created from DigitalGlobe, Inc., imagery and " +
        "funded under National Science Foundation awards 1043681, 1559691, and 1542736; Australia terrain data © Commonwealth of Australia (Geoscience Australia) 2017; " +
        "Austria terrain data © offene Daten Österreichs - Digitales Geländemodell (DGM) Österreich; Canada terrain data contains information licensed under the " +
        "Open Government Licence - Canada; Europe terrain data produced using Copernicus data and information funded by the European Union - EU-DEM layers; " +
        "Global ETOPO1 terrain data U.S. National Oceanic and Atmospheric Administration; Mexico terrain data source: INEGI, Continental relief, 2016; " +
        "New Zealand terrain data Copyright 2011 Crown copyright (c) Land Information New Zealand and the New Zealand Government (All rights reserved); " +
        "Norway terrain data © Kartverket; United Kingdom terrain data © Environment Agency copyright and/or database right 2015. All rights reserved; " +
        "United States 3DEP (formerly NED) and global GMTED2010 and SRTM terrain data courtesy of the U.S. Geological Survey. " +
        "Source: https://github.com/tilezen/joerd/blob/master/docs/attribution.md"

    private data class Tile(val x: Int, val y: Int)

    /** A pixel of the whole map. */
    private data class Pixel(val x: Int, val y: Int) {
        val tile get() = Tile(x / TILE, y / TILE)
    }

    private val permits = Semaphore(AT_ONCE)

    override suspend fun elevations(points: List<LatLon>): List<Double> = orFail(NAME) {
        val size = (TILE shl ZOOM).toDouble()
        val places = points.map { (it.lon + 180) / 360 * size - 0.5 to (1 - asinh(tan(it.lat * PI / 180)) / PI) / 2 * size - 0.5 }
        fun corners(place: Pair<Double, Double>): List<Pixel> {
            val x = floor(place.first).toInt()
            val y = floor(place.second).toInt()
            return listOf(Pixel(x, y), Pixel(x + 1, y), Pixel(x, y + 1), Pixel(x + 1, y + 1))
        }
        // Reads only the pixels it needs, because the images of a long road would fill the memory.
        val needed = places.flatMap(::corners).distinct().groupBy { it.tile }
        val heights = coroutineScope {
            needed.map { (tile, pixels) ->
                async(Dispatchers.IO) { permits.withPermit { image(tile).let { image -> pixels.map { it to height(image, it) } } } }
            }.awaitAll()
        }.flatten().toMap()
        if (folder != null && folder.exists()) withContext(Dispatchers.IO) { trim(folder) }
        places.map { place ->
            val (a, b, c, d) = corners(place).map(heights::getValue)
            val east = place.first - floor(place.first)
            val south = place.second - floor(place.second)
            (a * (1 - east) + b * east) * (1 - south) + (c * (1 - east) + d * east) * south
        }
    }

    /** 1/256 m steps, from 32,768 m below the sea. */
    private fun height(image: BufferedImage, pixel: Pixel): Double {
        val height = (image.getRGB(pixel.x % TILE, pixel.y % TILE) and 0xffffff) / 256.0 - 32768
        return if (height < LOWEST_ROAD_M) 0.0 else height
    }

    private suspend fun image(tile: Tile): BufferedImage {
        val file = folder?.resolve("$ZOOM-${tile.x}-${tile.y}.png")
        if (file != null && file.exists()) {
            read(file.readBytes())?.let { image ->
                Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis()))
                return image
            }
        }
        val bytes = load(tile)
        val image = checkNotNull(read(bytes)) { "Not an image" }
        if (file != null) keep(file, bytes)
        return image
    }

    private fun read(bytes: ByteArray): BufferedImage? = runCatching { ImageIO.read(bytes.inputStream()) }.getOrNull()?.takeIf { it.width == TILE && it.height == TILE }

    private suspend fun load(tile: Tile): ByteArray {
        repeat(TRIES - 1) {
            runCatching { ask(tile) }.onSuccess { return it }.onFailure { if (it is CancellationException) throw it }
        }
        return ask(tile)
    }

    private suspend fun ask(tile: Tile): ByteArray {
        val reply = http.get("https://s3.amazonaws.com/elevation-tiles-prod/terrarium/$ZOOM/${tile.x}/${tile.y}.png")
        check(reply.status.value == 200) { "HTTP ${reply.status.value}" }
        return reply.bodyAsBytes()
    }

    @Synchronized
    private fun keep(file: Path, bytes: ByteArray) {
        file.parent.createDirectories()
        // A server that stops now must not leave half a file.
        val part = file.resolveSibling("${file.fileName}.part")
        part.writeBytes(bytes)
        Files.move(part, file, REPLACE_EXISTING)
    }

    @Synchronized
    private fun trim(folder: Path) {
        val files = folder.listDirectoryEntries()
        var total = files.sumOf { it.fileSize() }
        if (total <= folderBytes) return
        for (old in files.sortedBy { it.getLastModifiedTime() }) {
            if (total <= folderBytes) break
            total -= old.fileSize()
            old.deleteIfExists()
        }
    }
}
