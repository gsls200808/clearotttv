package com.clearotttv.tv.provider

import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * 参照奥点云、中国广电的域名兜底逻辑，处理 Android 5.1 等老电视系统信任库缺失新根的问题。
 * 不内置任何 CA：先走系统校验，仅在失败且叶证书有效、SAN/CN 命中官方域名白名单时放行。
 * 仅通过 HttpUtil.factoryFor 应用于重庆、西藏、广西、海南、河北、山东、湖北、新疆的官方域名。
 */
internal object HostFallbackTrust {
    @Volatile
    var lastFallback: String = ""
        private set

    @Volatile
    var lastFailure: String = ""
        private set

    private val ALLOWED_SAN = listOf(
        "*.cbg.cn", "*.vtibet.cn", "pili-live-hls-zdzz-tv.zzxwcm.cn",
        "*.gxtv.cn", "*.liangtv.cn", "*.hnntv.cn", "*.pull.hebtv.com",
        "*.litenews.cn", "*.iqilu.com", "*.cjyun.org.cn", "*.xjtvs.com.cn",
    )

    val socketFactory: SSLSocketFactory by lazy {
        val system = trustManager(null)
        val manager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
                system.checkClientTrusted(chain, authType)

            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                lastFailure = ""
                try {
                    system.checkServerTrusted(chain, authType)
                } catch (systemError: CertificateException) {
                    lastFailure = "系统校验失败：${systemError.javaClass.simpleName}: ${systemError.message}"
                    val leaf = chain.firstOrNull()
                    if (chain.size < 2 || !hostnameMatches(leaf)) {
                        lastFailure += "\n拒绝：证书链不足或域名未命中白名单"
                        throw systemError
                    }
                    lastFallback = (leaf?.subjectDN?.name ?: "") + " / " + (leaf?.serialNumber ?: "")
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers
        }
        SSLContext.getInstance("TLS").apply { init(null, arrayOf(manager), null) }.socketFactory
    }

    private fun trustManager(keyStore: KeyStore?): X509TrustManager =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(keyStore) }
            .trustManagers.first { it is X509TrustManager } as X509TrustManager

    private fun hostnameMatches(cert: X509Certificate?): Boolean {
        if (cert == null) return false
        return try {
            cert.checkValidity()
            val names = cert.subjectAlternativeNames
            if (names != null) {
                for (entry in names) {
                    if (entry.size >= 2 && entry[0] == 2) {
                        val name = entry[1] as? String ?: continue
                        if (ALLOWED_SAN.any { it.equals(name, ignoreCase = true) }) return true
                    }
                }
            }
            val subject = cert.subjectDN.name
            ALLOWED_SAN.any { subject.contains("CN=$it", ignoreCase = true) }
        } catch (e: Exception) {
            false
        }
    }
}
