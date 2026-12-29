package yabrp.android

import android.os.Looper
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

/** Only for a test that hangs. No test waits for it. */
private const val HANGS_S = 120L

/**
 * The network of the app in the tests. It knows how many calls are on their way, so a test can wait for the answers and not for a time.
 * When a call counts as done, its answer is already in the queue of the main thread.
 */
object Calls : CoroutineDispatcher() {
    private val lock = Object()
    private var open = 0

    val none get() = synchronized(lock) { open == 0 }

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        synchronized(lock) { open++ }
        Dispatchers.IO.dispatch(context) {
            try {
                block.run()
            } finally {
                synchronized(lock) { open--; lock.notifyAll() }
            }
        }
    }

    /** Waits until no call is on its way. Not for a test whose server holds an answer. */
    fun await() = synchronized(lock) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(HANGS_S)
        while (open > 0) {
            val left = TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime())
            if (left <= 0) throw AssertionError("$open calls got no answer: " + Thread.getAllStackTraces().values.filter { stack -> stack.any { "YabrpClient" in it.className } }.joinToString("\n---\n") { it.take(25).joinToString("\n") })
            lock.wait(left)
        }
    }
}

/**
 * Android ends the app when another thread than the main one touches a screen. [Model.client] reads the store after each answer, on the
 * thread that goes on with it, so the stores of the tests look there.
 */
object MainOnly {
    private val wrong = CopyOnWriteArrayList<String>()

    fun look() {
        if (!Looper.getMainLooper().isCurrentThread) wrong += Thread.currentThread().name
    }

    /** The other threads that went on with an answer since the last time. */
    fun others(): List<String> = wrong.toList().also { wrong.clear() }
}

/** The thread of the test is the main thread, as in the app. Answers of the server wait for it and never run beside the test. */
class MainThread : CoroutineDispatcher() {
    private val waiting = LinkedBlockingQueue<Runnable>()
    private val thread = Thread.currentThread()

    override fun isDispatchNeeded(context: CoroutineContext) = Thread.currentThread() !== thread
    override fun dispatch(context: CoroutineContext, block: Runnable) = waiting.put(block)

    /** Makes [until] look again, for something that happened on the server. */
    fun wake() = waiting.put(Runnable { })

    /** Runs what is there already. */
    fun run() {
        while (true) (waiting.poll() ?: return).run()
    }

    /** Runs everything until no answer is on its way and nothing is left to do. */
    fun idle() {
        do {
            run()
            Calls.await()
        } while (waiting.isNotEmpty())
    }

    /** Runs what comes in until [what] is true. */
    fun until(what: () -> Boolean, state: () -> Any?) {
        while (!what()) (waiting.poll(HANGS_S, TimeUnit.SECONDS) ?: throw AssertionError("Still waiting. ${state()}")).run()
    }
}
