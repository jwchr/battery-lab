plugins {
    id("com.android.application") version "9.5.2" apply false
    id("org.jetbrains.kotlin.jvm") version "2.4.21" apply false
}

// Version stamp shown top right on every screen (Jeff, Dec 5, 2026: "I want a version number, the day,
// and the time on the top right of every app."). Git commit (8 or more characters, "+" when built from
// uncommitted changes) plus the Eastern day and time of the build, e.g.
// "35891dd1 · Saturday, December 5 · 1:40am". Modules read it as BuildConfig.BUILD_STAMP.
fun gitOutput(vararg args: String): String? = runCatching {
    providers.exec {
        commandLine("git", *args)
        isIgnoreExitValue = true
    }.standardOutput.asText.get().trim()
}.getOrNull()

// Note: the configuration cache is off in this project (gradle.properties). If it is ever turned on,
// a cached configuration would keep an old build time; move this into a ValueSource first.
val buildStamp: String = run {
    // Only this repo's own git: a copy without .git (a source zip inside another repo) says "nogit"
    // instead of showing the outer repo's commit. In a worktree .git is a file, which still counts.
    val ownGit = rootDir.resolve(".git").exists()
    val sha = (if (ownGit) gitOutput("rev-parse", "--short=8", "HEAD") else null)
        ?.takeIf { it.matches(Regex("[0-9a-f]{8,}")) } ?: "nogit"
    val dirty = if (sha != "nogit" && !gitOutput("status", "--porcelain").isNullOrEmpty()) "+" else ""
    val time = java.time.ZonedDateTime.now(java.time.ZoneId.of("America/New_York"))
    val day = time.format(java.time.format.DateTimeFormatter.ofPattern("EEEE, MMMM d", java.util.Locale.US))
    val clock = time.format(java.time.format.DateTimeFormatter.ofPattern("h:mma", java.util.Locale.US)).lowercase()
    "$sha$dirty · $day · $clock"
}
extra["buildStamp"] = buildStamp
