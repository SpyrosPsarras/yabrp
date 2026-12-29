// Only for the builds on GitHub: Google's copy of Maven Central first, because Maven Central refuses too many requests from there.
val mirror = "https://maven-central.storage-download.googleapis.com/maven2/"
fun RepositoryHandler.mirrorFirst() { val m = maven { name = "CentralMirror"; setUrl(mirror) }; remove(m); addFirst(m) }
beforeSettings { pluginManagement.repositories.mirrorFirst(); pluginManagement.repositories.gradlePluginPortal(); pluginManagement.repositories.google() }
settingsEvaluated { dependencyResolutionManagement.repositories.mirrorFirst() }
