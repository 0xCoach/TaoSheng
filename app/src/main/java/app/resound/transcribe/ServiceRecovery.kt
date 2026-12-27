package app.resound.transcribe

/** 仅记录本进程的短期故障。换网络或配置时丢弃旧轮次的判断。 */
internal class ServiceRecovery {
    private data class Outage(val first: Long, val retry: Long)
    private val outages = mutableMapOf<TranscribeSource, Outage>()

    @Synchronized fun waiting(source: TranscribeSource, now: Long): Boolean =
        outages[source]?.let { now in it.first until it.retry } == true

    @Synchronized fun failed(source: TranscribeSource, now: Long) {
        if (waiting(source, now)) return
        val start = outages[source]?.first?.coerceAtMost(now) ?: now
        outages[source] = Outage(start, TranscribePolicy.retryWhenUnreachableAt(start, now))
    }

    @Synchronized fun recovered(source: TranscribeSource) {
        outages.remove(source)
    }
}
