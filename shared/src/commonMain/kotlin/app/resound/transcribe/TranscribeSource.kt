package app.resound.transcribe

enum class TranscribeSource(val title: String) {
    Doubao("豆包"), Local("本地"), Custom("自定义"), OfficialCloud("官方转写服务");

    val canRunOffline: Boolean get() = this == Local || this == OfficialCloud

    companion object {
        /** 界面上的排列：官方、本地、豆包、自定义（存储按名字，不依赖枚举顺序） */
        val displayOrder: List<TranscribeSource> get() = listOf(OfficialCloud, Local, Doubao, Custom)
    }
}
