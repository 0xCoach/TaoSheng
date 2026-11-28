package app.resound.transcribe

enum class TranscribeSource(val title: String) {
    Doubao("豆包"), Local("本地"), Custom("自定义"), OfficialCloud("涛声云端");

    val canRunOffline: Boolean get() = this == Local || this == OfficialCloud
}
