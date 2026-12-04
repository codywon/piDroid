package com.pi.app.network

import com.pi.app.data.storage.AppPreferences
import okhttp3.Interceptor
import okhttp3.Response

class AuthInterceptor(
    private val serverUrlProvider: () -> String,
    private val tokenProvider: () -> String
) : Interceptor {
    constructor(prefs: AppPreferences) : this(
        serverUrlProvider = { prefs.serverUrl },
        tokenProvider = { prefs.authToken }
    )

    override fun intercept(chain: Interceptor.Chain): Response {
        val originalRequest = chain.request()

        // 请求已经自带 Authorization 时必须原样放行。
        // 扫码配对 / 手动配置的「试连」用的是刚扫到的新 Token，而本地 prefs 里可能还是
        // 上一轮配对的旧 Token。这里若无条件覆盖，轮换 Token 后握手永远用旧值，
        // 结果就是 401 且永远无法重新配对（旧版 bug）。
        if (originalRequest.header("Authorization") != null) {
            // 候选 Token 的 401 只说明「这一把填错了」，不参与全局失效判定
            return classify(chain.proceed(originalRequest), usedStoredToken = false)
        }

        val token = tokenProvider().trim()
        if (token.isEmpty()) {
            return chain.proceed(originalRequest)
        }

        // 只对「网关自己」附加 Token。这个 client 并不是只跑网关流量：技能市场的兜底
        // 直连（`https://skills.sh/api/search`）用的就是它。无条件附加等于把伴侣 PC 的
        // 全权凭据交给第三方；而且外站的 401 还会被 [classify] 误判成「网关收回了密钥」，
        // 反过来弹窗逼用户重新扫码。判定逻辑见 [AuthScope]。
        if (!AuthScope.shouldAttachToken(serverUrlProvider(), originalRequest.url.toString())) {
            return chain.proceed(originalRequest)
        }

        val requestBuilder = originalRequest.newBuilder()
            .header("Authorization", "Bearer $token")

        val response = chain.proceed(requestBuilder.build())
        // 请求飞行期间用户可能点了「断开连接」清空 prefs：那种情况下这个 401 与手里的值无关
        return classify(response, usedStoredToken = tokenProvider().trim() == token)
    }

    /**
     * 只做一件事：把「网关拒绝了我们存的 Token」这个事实交给 [AuthRejectionSignal]，
     * 让轮询能停下、界面能提示重新扫码（此前这类 401 被各条轮询静默吞掉，
     * 网关日志却满屏都是）。
     *
     * 调用方必须保证这条响应**来自网关本身**（见 [AuthScope]）；外站返回的 401
     * 说明不了本机密钥是否有效，拿它置位会让正在用的会话被莫名停掉。
     */
    private fun classify(response: Response, usedStoredToken: Boolean): Response {
        // 跨源重定向后的外站 401/200（例如网关 302 到第三方页）绝不得污染本地网关密钥状态
        if (!AuthScope.shouldAttachToken(serverUrlProvider(), response.request.url.toString())) {
            return response
        }
        AuthRejectionSignal.apply(
            AuthRejection.verdict(
                statusCode = response.code,
                wwwAuthenticate = response.headers["WWW-Authenticate"],
                usedStoredToken = usedStoredToken
            )
        )
        return response
    }
}
