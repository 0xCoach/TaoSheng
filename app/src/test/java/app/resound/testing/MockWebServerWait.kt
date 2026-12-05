package app.resound.testing

import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.util.concurrent.TimeUnit

/**
 * 取下一条收到的请求，最多等 [seconds] 秒。
 * 不带超时的 takeRequest() 在请求没发出时会一直等，整个测试进程卡死；这里改为直接失败。
 */
fun MockWebServer.takeRequestOrFail(seconds: Long = 5): RecordedRequest =
    takeRequest(seconds, TimeUnit.SECONDS) ?: throw AssertionError("等了 $seconds 秒没有收到请求")
