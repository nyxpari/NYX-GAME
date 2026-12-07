package com.nyxgame.app

/**
 * Games that have a picture in assets/images (file names live in index.html -> CATALOG).
 * An installed app matches an entry by package prefix or by its launcher label.
 */
object GameCatalog {
    class Entry(val id: String, val packages: List<String>, val labels: List<String>)

    val entries = listOf(
        Entry("pubg", listOf("com.tencent.ig", "com.pubg.", "com.vng.pubgmobile", "com.rekoo.pubgm", "com.tencent.tmgp.pubgmhd"), listOf("pubg")),
        Entry("freefire", listOf("com.dts.freefireth", "com.dts.freefiremax"), listOf("free fire")),
        Entry("deltaforce", listOf("com.proxima.dfm", "com.garena.game.df"), listOf("delta force")),
        Entry("mlbb", listOf("com.mobile.legends", "com.mobilelegends.", "com.vng.mlbbvn"), listOf("mobile legends")),
        Entry("fortnite", listOf("com.epicgames.fortnite"), listOf("fortnite")),
        Entry("efootball", listOf("jp.konami.pesam", "jp.konami.efootball"), listOf("efootball")),
        Entry("cs2", emptyList(), listOf("counter-strike", "counter strike", "cs2")),
        Entry("dota2", listOf("com.valvesoftware.underlords"), listOf("dota")),
        Entry("ww2", emptyList(), listOf("world war", "ww2"))
    )

    private val callOfDuty = listOf("com.activision.callofduty", "com.garena.game.codm", "com.tencent.tmgp.cod", "com.vng.codmvn")
    private val speedtest = listOf("org.zwanoo.android.speedtest")

    fun matches(entry: Entry, packageName: String, label: String): Boolean {
        val lower = label.lowercase()
        return entry.packages.any { packageName.startsWith(it) } || entry.labels.any { lower.contains(it) }
    }

    fun isCod(packageName: String) = callOfDuty.any { packageName.startsWith(it) }
    fun isSpeedtest(packageName: String) = speedtest.any { packageName.startsWith(it) }
}
