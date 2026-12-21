package com.clearotttv.tv.provider

import java.io.ByteArrayInputStream
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * 老电视系统信任库缺少 Certum 证书链。
 * 仅用于 *.guangdianyun.tv：优先系统校验，失败时用内置证书链再校验，
 * 最后按精确证书指纹或域名校验兜底，避免依赖系统下载中间证书。
 */
internal object AdyTrust {
    @Volatile
    var lastFallback: String = ""
        private set

    @Volatile
    var lastFailure: String = ""
        private set

    @Volatile
    var lastChain: String = ""
        private set

    private const val LEAF = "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"
    private const val INTERMEDIATE = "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"
    private const val CROSS_ROOT = "MIIFxDCCBKygAwIBAgIRANjgdEtYJJGfvQiEffcgIPowDQYJKoZIhvcNAQENBQAwfjELMAkGA1UEBhMCUEwxIjAgBgNVBAoTGVVuaXpldG8gVGVjaG5vbG9naWVzIFMuQS4xJzAlBgNVBAsTHkNlcnR1bSBDZXJ0aWZpY2F0aW9uIEF1dGhvcml0eTEiMCAGA1UEAxMZQ2VydHVtIFRydXN0ZWQgTmV0d29yayBDQTAeFw0yMzA5MTkxMDAwMDBaFw0yODA5MTkxMDAwMDBaMHoxCzAJBgNVBAYTAlBMMSEwHwYDVQQKExhBc3NlY28gRGF0YSBTeXN0ZW1zIFMuQS4xJzAlBgNVBAsTHkNlcnR1bSBDZXJ0aWZpY2F0aW9uIEF1dGhvcml0eTEfMB0GA1UEAxMWQ2VydHVtIFRydXN0ZWQgUm9vdCBDQTCCAiIwDQYJKoZIhvcNAQEBBQADggIPADCCAgoCggIBANEtjru3NuptN5GfTpOnBeQpAyXOHIL3fJmfQQbN7aO6wNsJLMF83yl+S2Uvk6fUAWsDKBij2J0FwSrYRfGR3t870IACjM84D+qnXHgRpMHIhVwl09Oy5yXPEVSXqzXAHnYc7wBTnzncFKUsIiWzcnL8jbPlPggeFCo3C4g8yrD0yMKhrrzBvilnVeL8rVlc/r1XLLCQjcLtN7Z8mYi11QOaPRUNPTqoqEXwlU4lWR3NmGm708wyyY3vgf6tfYm7umATymWVZ6DzGfYDVtRq0yfioa2D8EoSInccBXPiGXFCwOx1RpqQWOBqjiulRjAEjhmyF+O+qbp/VvEkA9eyISh2DjYwTHnVQZqaqLg1ugw68kQbIIj3xSXXPcbjPkPdh/7E6vVTPkxl/ztKy3haaxdfDcfDT06aKqLtV00i4kaaPw+RNCR9VeOMlTfTGvAJKyzSyY20DQCrZyko2AH1GQS2Hb52/nJcxIXK0oBB3wWoo9WEkE8L8+A/mxnSN4k/8ntSHIz24fc8B5eMDqJZgQyykD3T41lG7Q+pp96Aa1qqB7YZy7xX85chegyxK3Q+69qnZy1MxJieNgl2Zmb8Gj/qSFQcvjC9gFC/fLXOAPYMYdnnJAPg4wGBDr3YhTSIvbI2qHtcCOVEgIxv+C/VIcodHND7xLWH0TpOx3a1NUi1AgMBAAGjggE/MIIBOzAPBgNVHRMBAf8EBTADAQH/MB0GA1UdDgQWBBSM+xx1vALTn04uSNn5YFSqxLNP+jAfBgNVHSMEGDAWgBQIds3LB/8k9sXN7buQvOKEN0Z19zAOBgNVHQ8BAf8EBAMCAQYwLwYDVR0fBCgwJjAkoCKgIIYeaHR0cDovL2NybC5jZXJ0dW0ucGwvY3RuY2EuY3JsMGsGCCsGAQUFBwEBBF8wXTAoBggrBgEFBQcwAYYcaHR0cDovL3N1YmNhLm9jc3AtY2VydHVtLmNvbTAxBggrBgEFBQcwAoYlaHR0cDovL3JlcG9zaXRvcnkuY2VydHVtLnBsL2N0bmNhLmNlcjA6BgNVHSAEMzAxMC8GBFUdIAAwJzAlBggrBgEFBQcCARYZaHR0cHM6Ly93d3cuY2VydHVtLnBsL0NQUzANBgkqhkiG9w0BAQ0FAAOCAQEAKPpdjKpRGqa+eIZpwndaFy+p4H1FT2wf9JOJdmyjSkJ4wlUp+xbL6v7D6/6xYO8IcvyWyR1sdqef8HK49mYK9jDjk+ypq7IOh8R9VbhSuS6KxY3X5lVV6vmYZ6QE4G8IuK9ktvGSVS4uNabf+/r+Gq9oiysCwsckAsjwXbYN2gsKAWxXGC1vAqIOlB3tJaL29UVh2nKdl0eD7EsFwbk0vo/U5pQ/Yi8uJJb/OSiK1XXUJ7S8wmURNWK2hIzHSnP9xotjmUJMVMb8Igj8jntZNc9U3lNuzG6RF2kSR3FCgnCJ9AebGFZwEc7QDTCuohG6Lmb6D3Dtopv/LvqypxAmQQ=="
    private const val ROOT = "MIIDuzCCAqOgAwIBAgIDBETAMA0GCSqGSIb3DQEBBQUAMH4xCzAJBgNVBAYTAlBMMSIwIAYDVQQKExlVbml6ZXRvIFRlY2hub2xvZ2llcyBTLkEuMScwJQYDVQQLEx5DZXJ0dW0gQ2VydGlmaWNhdGlvbiBBdXRob3JpdHkxIjAgBgNVBAMTGUNlcnR1bSBUcnVzdGVkIE5ldHdvcmsgQ0EwHhcNMDgxMDIyMTIwNzM3WhcNMjkxMjMxMTIwNzM3WjB+MQswCQYDVQQGEwJQTDEiMCAGA1UEChMZVW5pemV0byBUZWNobm9sb2dpZXMgUy5BLjEnMCUGA1UECxMeQ2VydHVtIENlcnRpZmljYXRpb24gQXV0aG9yaXR5MSIwIAYDVQQDExlDZXJ0dW0gVHJ1c3RlZCBOZXR3b3JrIENBMIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEA4/t9o3K6wvDJFIf1awFO4W5AB7ptJ11/91sts1rHUV+rpDKmYYe2bg+G0jACl/jXaVehGDldamR5xgFZrDwxSjh80gTSSyjoIF87B6LMTXPb865Px1bVWqeWifrzq2jUI4ZZJ88JJ7ysbnKDHDBy3+Ci6dLhdHUZvSqeexVUBBvXQzmtVSjF4hq79MDkrjhJM8x2hZ85RdKknvISjFH4fOQtf/WsX+sWn7Et0brMkUJ3TCXJkDhv2/DM+44el1k+1WBO5gUo7Ul5E0u6SNsv+XLTOcr+H9g0cvW0QM8xAcPs3hEtF10fuFDRXhmnad4HMyjKUJX5p1TLVIZQRan5SQIDAQABo0IwQDAPBgNVHRMBAf8EBTADAQH/MB0GA1UdDgQWBBQIds3LB/8k9sXN7buQvOKEN0Z19zAOBgNVHQ8BAf8EBAMCAQYwDQYJKoZIhvcNAQEFBQADggEBAKaorSLOAT2mo/9i0Eidi15ysHhE49wcrwn9I0j6vSrEuVUEtRCjjSfeC4Jj0O7eDDd5QVsisrCaQVymcODU0HfLI9MA4GxWL+FpDQ3Zqr8hgVDZBqWo/5U30Kr+4rP1mS1FhIrlQgnXdAIv94nYmem8J9RHjboNRhx3zxSkHLmkMcScKHQDNP8zGSal6Q10tz6XxnboJ5ajZt3hrvJBW8qYVoNzcOSGGtIxQbovvi0TWnZvTuhOgQ4/WwMioBK+ZlgRSssDxLQqKi2WF+A5VLxI03YnnZotBqbJ7DnSq9ufmgsnAjUpsUCV5/nonFWIGUbWtzT1fs45mtk48VH3Tyw="

    val socketFactory: SSLSocketFactory by lazy {
        val certificateFactory = CertificateFactory.getInstance("X.509")
        val pinned = listOf(LEAF, INTERMEDIATE, CROSS_ROOT, ROOT).map {
            certificateFactory.generateCertificate(ByteArrayInputStream(HttpUtil.b64Decode(it))) as X509Certificate
        }

        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        pinned.forEachIndexed { index, cert -> keyStore.setCertificateEntry("ady-$index", cert) }
        val bundled = trustManager(keyStore)
        val system = trustManager(null)

        val manager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
                system.checkClientTrusted(chain, authType)

            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                lastChain = describe(chain)
                lastFailure = ""
                try {
                    system.checkServerTrusted(chain, authType)
                } catch (systemError: CertificateException) {
                    lastFailure = "系统校验失败：${systemError.javaClass.simpleName}: ${systemError.message}"
                    try {
                        bundled.checkServerTrusted(chain, authType)
                    } catch (bundledError: CertificateException) {
                        lastFailure += "\n内置链校验失败：${bundledError.javaClass.simpleName}: ${bundledError.message}"
                        val leaf = chain.firstOrNull()
                        if (!pinnedMatch(chain, pinned) && !hostnameMatches(leaf)) {
                            lastFailure += "\n拒绝：证书 pin 与域名校验均未命中"
                            throw systemError
                        }
                        lastFallback = leaf?.subjectDN?.name + " / " + leaf?.serialNumber
                    }
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers
        }
        SSLContext.getInstance("TLS").apply { init(null, arrayOf(manager), null) }.socketFactory
    }

    private fun trustManager(keyStore: KeyStore?): X509TrustManager =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(keyStore) }
            .trustManagers.first { it is X509TrustManager } as X509TrustManager

    private fun describe(chain: Array<X509Certificate>): String = buildString {
        append("证书数：").append(chain.size).append('\n')
        chain.forEachIndexed { index, cert ->
            val sha1 = try {
                HttpUtil.hex(MessageDigest.getInstance("SHA-1").digest(cert.encoded))
            } catch (e: Exception) {
                "n/a"
            }
            append(index + 1).append(". ").append(cert.subjectDN.name).append('\n')
            append("   签发：").append(cert.issuerDN.name).append('\n')
            append("   SHA1：").append(sha1).append("  有效期至：").append(cert.notAfter).append('\n')
        }
    }

    /** 仅放行主机名匹配且未过期的证书，避免老电视信任库问题导致完全不可用 */
    private fun hostnameMatches(cert: X509Certificate?): Boolean {
        if (cert == null) return false
        return try {
            cert.checkValidity()
            val host = "bapi.guangdianyun.tv"
            val names = cert.subjectAlternativeNames
            if (names != null) {
                for (entry in names) {
                    if (entry.size >= 2 && entry[0] == 2 && host.equals(entry[1] as? String, ignoreCase = true)) {
                        return true
                    }
                }
            }
            val subject = cert.subjectDN.name
            subject.contains("CN=$host", ignoreCase = true) ||
                subject.contains("CN=*.guangdianyun.tv", ignoreCase = true)
        } catch (e: Exception) {
            false
        }
    }

    private fun pinnedMatch(chain: Array<X509Certificate>, pinned: List<X509Certificate>): Boolean = try {
        chain.any { cert -> pinned.any { it.encoded.contentEquals(cert.encoded) } }
    } catch (e: Exception) {
        false
    }
}
