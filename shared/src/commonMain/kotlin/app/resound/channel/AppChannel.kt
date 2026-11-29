package app.resound.channel

data class PaymentChannels(
    val redemptionCode: Boolean,
    val wechat: Boolean,
    val alipay: Boolean,
)

enum class AppChannel(
    val id: String,
    val selfUpdateEnabled: Boolean,
    val paymentChannels: PaymentChannels,
) {
    DIRECT("direct", true, PaymentChannels(redemptionCode = true, wechat = true, alipay = true)),
    STORE("store", false, PaymentChannels(redemptionCode = false, wechat = false, alipay = false));

    companion object {
        fun fromId(id: String): AppChannel = entries.first { it.id == id }
    }
}
