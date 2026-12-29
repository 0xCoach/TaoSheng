package app.resound.transcribe.local

internal object KirinPolicy {
    fun candidate(qnn: Boolean, identity: String, pageSize: Long): Boolean {
        // 当前随包 HiAI 依赖只按 4 KiB 对齐，未知页大小或更大页设备沿用 CPU。
        if (qnn || pageSize != 4096L) return false
        val name = identity.lowercase()
        return listOf("kirin", "huawei", "hisilicon", "honor", "harmonyos", "卓易通", "zhuoyitong", "droidlink", "hisi_")
            .any { name.contains(it) }
    }

    fun graphs(frames: Int, language: LocalAsrLanguage): List<Int> = when {
        language != LocalAsrLanguage.Auto -> emptyList()
        frames in 1..107 -> listOf(128, 404)
        frames in 108..400 -> listOf(404)
        else -> emptyList()
    }
}
