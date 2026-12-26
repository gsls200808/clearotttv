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
 * 老电视（如康佳 Android 5.1）系统信任库缺少 CFCA/DigiCert 证书。
 * 仅用于 *.5gtv.com.cn 与 *.10099.com.cn：优先系统校验，失败时用内置证书链再校验，
 * 最后按精确证书指纹或域名校验兜底。
 */
internal object CbnTrust {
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
    private const val CROSS_ROOT = "MIIHCTCCBPGgAwIBAgIQNAETEANMWITipwaE+WIFUjANBgkqhkiG9w0BAQsFADBWMQswCQYDVQQGEwJDTjEwMC4GA1UECgwnQ2hpbmEgRmluYW5jaWFsIENlcnRpZmljYXRpb24gQXV0aG9yaXR5MRUwEwYDVQQDDAxDRkNBIEVWIFJPT1QwHhcNMjYxMDEzMTE0MDEyWhcNMjkxMDEyMTE0MDEyWjBhMQswCQYDVQQGEwJDTjEwMC4GA1UECgwnQ2hpbmEgRmluYW5jaWFsIENlcnRpZmljYXRpb24gQXV0aG9yaXR5MSAwHgYDVQQDDBdDRkNBIEdsb2JhbCBSU0EgUk9PVCBHMjCCAiIwDQYJKoZIhvcNAQEBBQADggIPADCCAgoCggIBAKmF8kjIRa7lpClyYC2JcnYRv5EQeN5Ws36t9O1oVGhV11upZjUCdgJ1QR5VPEhoi3nAz6kfVk/ycyoBB8VDCE50CJgiwG2+b6fzBi1yHrXR44SM9C9isRhM7vkkLk6yMRKzEHn9Ec1w/8Ald1wIQ+4IaLNvRLxzjkCpg5bBYh0N27WJhGP0hxK6csC60IUUrIa+WrsQVEyQoEdJ62A9Kc6GHbktSk34fE1LjAU/qm52Z/nVGGzw7a3tyt2R8Mj3UPZ8zOF4NEyd4meFz6Jcz9G2xOzZ99EKLFiqAj8xQQcfUo+KMI0/ba05lf0vAEmk9D2fs8748yWwQECcpm6VUg4zTZII5HlC2PkW+Nj9mjoJ7GeGDDmNwW9jYEOuHRmt5rWhZPbK6wgd+ywJT/5REOrU8jbG/DNeLZeSMe1CCTqz/HVQFGYpEbYdPYEzogl9zHybFmpONBJJoxh122oN2N3sL1oA3tnbZ6L8t0UZu4Hi7jNgz983qaCAukXVqeI+aVORe97CoNfhdgsTSEUN5uZ4gxQrTY7JAYwS2MnQxXsAwmEeQ+yT1T37jfEaYrj0kQdqF230nBv/PORIV5tb42g5ZcLMoplQiqzhS4Z/v1D8BJr6XMwBgiL+6KYiAObNod1JXVj1+Xyu33O4KKcA2Fb9i9WffE4uaDPcT5t6++TXAgMBAAGjggHGMIIBwjBuBggrBgEFBQcBAQRiMGAwKAYIKwYBBQUHMAGGHGh0dHA6Ly9vY3NwLmNmY2EuY29tLmNuL29jc3AwNAYIKwYBBQUHMAKGKGh0dHA6Ly9ndGMuY2ZjYS5jb20uY24vZXZyb290L2V2cm9vdC5jZXIwHwYDVR0jBBgwFoAU4/4t/SjQC7W6tqLEvwaqBYyT+y8wgZsGA1UdIASBkzCBkDAHBgVngQwBATAIBgZngQwBAgIwPAYHYIEchu8qAzAxMC8GCCsGAQUFBwIBFiNodHRwOi8vd3d3LmNmY2EuY29tLmNuL3VzL3VzLTEyLmh0bTA9BghggRyG7yoEATAxMC8GCCsGAQUFBwIBFiNodHRwOi8vd3d3LmNmY2EuY29tLmNuL3VzL3VzLTEyLmh0bTAPBgNVHRMBAf8EBTADAQH/MDwGA1UdHwQ1MDMwMaAvoC2GK2h0dHA6Ly9jcmwuY2ZjYS5jb20uY24vZXZyY2EvUlNBL2FsbENSTC5jcmwwDgYDVR0PAQH/BAQDAgEGMB0GA1UdDgQWBBT7VAETEANMWITipwaE+WIFXRKJtzATBgNVHSUEDDAKBggrBgEFBQcDATANBgkqhkiG9w0BAQsFAAOCAgEALeYHU6JT/4e3PAwRAWXZ1O/CNmLrqIAzr7lQMvfifugJ2vEctx8Ive4ErYAbb2757g6UZJOP/Eiou98A0rETrYhRYJ3fMnT4Lgoa6Rk/Cu5cHZCrDc+lIZ1zf/S6PK13nFnFNwwKxGSj0H2T8C/+dckqSJoEboxSkLjQiXYPWRm0v/ytNKzEZCOQ6KSQ4LYWQTP7n/WuNNh+6cT0lDeEG4foaVRKWAYWX0GL64I++J0id7PGzgeJu8DvDWMMRtjD00WDItVpoFVBObxg1APz13WP45fD6fUIgAy1Q2A9DpUhN1eIZ+K/WoauM3PK1ELLQ2DJGA14g6a59PGvShrtNHLL/+Pdk2Ml04rG9LLHfQe84DZ/epPxol4BD/XEXrdRY0hvmFu/tzAnj/lOvsRY2Q7YBmvW8N4QUscWIxNidJjlPdZofg7zJZJwBUxTAQDYA41V9T3oU6uf+JnmT1KurxbgRNNBqqLhmO+DJC8S8cDgIbfOKAU7BwKaCWpZLv4sDBn1xLpjF6fPzE6pJGpHWXYrpyoOK/cVnJsGoVkfa3NpXjqQNtwCjF0GJWL+KLJR9C48od38EgtL+IKWw6D2ER3R8R2Ez7S3JHRPzOfSYw7OubwOykzOM52WYLGqsqPi+Hu6nLo3DXMaHE/Cp9hDkbvQ0uhR6phbopyCavbcruw="
    private const val ROOT = "MIIFjTCCA3WgAwIBAgIEGErM1jANBgkqhkiG9w0BAQsFADBWMQswCQYDVQQGEwJDTjEwMC4GA1UECgwnQ2hpbmEgRmluYW5jaWFsIENlcnRpZmljYXRpb24gQXV0aG9yaXR5MRUwEwYDVQQDDAxDRkNBIEVWIFJPT1QwHhcNMTIwODA4MDMwNzAxWhcNMjkxMjMxMDMwNzAxWjBWMQswCQYDVQQGEwJDTjEwMC4GA1UECgwnQ2hpbmEgRmluYW5jaWFsIENlcnRpZmljYXRpb24gQXV0aG9yaXR5MRUwEwYDVQQDDAxDRkNBIEVWIFJPT1QwggIiMA0GCSqGSIb3DQEBAQUAA4ICDwAwggIKAoICAQDXXWvNED8fBVnVBU03sQ7smCuOFR36k0sXgiFxEFLXUWRwFsJVaU2OFW2fvwwbwuCjZ9YMrM8irq93VCpLTIpTUnrD7i7es3ElweldPe6hL6P3KjzJIx1qqx2hp/Hz7KDVRM8Vz3IvHWOX6Jn5/ZOkVIBMUtRSqy5J35DNuF++P96hyk0g1CXohClTt7GIH//62pCfCqktQT+x8Rgp7hZZLDRJGqgG16iI0gNyejLi6mhNbiyWZXvKWfry4t3uMCz7zEasxGPrb382KzRzEpR/38wmnvFyXVBlWY9ps4deMm/DGIq1lY+wejfeWkU7xzbh72fROdOXW3NiGUgthxwG+3SYIElz8AXSG7Ggo7cbcNOIabla1jj0Ytwli3i/+Oh+uFzJlU9fpy25IGvPa931DfSCt/SyZi4QKPaXWnuWFo8BGS1sbn85WAZkgwGDg8NNkt0yxoekN+kWzqotaK8KgWU6cMGbrU1tVMoqLUuFG7OA5nBFDWteNfB/O7ic5ARwiRIlk9oKmSJgamNgTnYGmE69g60dWIolhdLHZR4tjsbftsbhf4oEIRUpdPA+nJCdDC7xij5aqgwJHsfVPKPtl8MeNPo4+QgO48BdK4PRVmrJtqhUUy54Mmc9gn900PvhtgVguXDbjgv5E1hvcWAQUhC5wUEJ73IfZzF4/5YFjQIDAQABo2MwYTAfBgNVHSMEGDAWgBTj/i39KNALtbq2osS/BqoFjJP7LzAPBgNVHRMBAf8EBTADAQH/MA4GA1UdDwEB/wQEAwIBBjAdBgNVHQ4EFgQU4/4t/SjQC7W6tqLEvwaqBYyT+y8wDQYJKoZIhvcNAQELBQADggIBACXGumvrh8vegjmWPfBEp2uEcwPenStPuiB/vHiyz5ewG5zz13ku9Ui20vsXiObTej/tUxPQ4i9qecsAIyjmHjdXNYmEwnZPNDatZ8POQQaIxffu2Bq41gt/UP+TqhdLjOztUmCypAbqTuv0axn96/Ua4CUqmtzHQTb3yHQFhDmVOdYLO6Qn+gjYXB74BGBSESgoA//vU2YApUo0FmZ8/Qmkrp5nGm9BC2sGE5uPhnEFtC+NiWYzKXZUmhH4J/qyP5Hgzg0b8zAarb8iXRvTvyUFTeGSGn+ZnzxEk8rUQElsgIfXBDrDMlI1Dlb4pd19xIsNER9Tyx6yF7Zod1rg1MvIB671Oi6ON7fQAUtDKXeMOZePglr4UeWJoBjnaH9dCi77o0cOPaYjesYBx4/IXr9tgFa+iiS6M+qf4TIRnvHST4D2G0CvOJ4RUHlzEhLN5mydLIhyPDCBBpEi6lmt2hkuIsKNuYyH4Ga8cyNfIWRjgEj1oDwYPZTISEEdQLpe/v5WOaHIz16eGWRGENoXkbcFgKyLmZJ956LYBws2J+dIeWCKw9cTXPhyQN9Ky8+ZAAoACxGV2lZFA4gKn2fQ1XmxqI1AbQ3CekD6819kR5LLU7m7Wc5P/dAVUwHY3+vZ5nbv0CO7O6l5s9UCKc2Jo5YPSjXnTkLAdc0Hz+Ys63su"
    private const val LOGIN_LEAF = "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"
    private const val LOGIN_INTERMEDIATE = "MIIFxjCCBK6gAwIBAgIQDwa7CTBhSCZ/yhtxwduAfTANBgkqhkiG9w0BAQsFADBhMQswCQYDVQQGEwJVUzEVMBMGA1UEChMMRGlnaUNlcnQgSW5jMRkwFwYDVQQLExB3d3cuZGlnaWNlcnQuY29tMSAwHgYDVQQDExdEaWdpQ2VydCBHbG9iYWwgUm9vdCBHMjAeFw0yMjEyMTUwMDAwMDBaFw0zMjEyMTQyMzU5NTlaMFsxCzAJBgNVBAYTAlVTMRcwFQYDVQQKEw5EaWdpQ2VydCwgSW5jLjEzMDEGA1UEAxMqR2VvVHJ1c3QgRzIgVExTIENOIFJTQTQwOTYgU0hBMjU2IDIwMjIgQ0ExMIICIjANBgkqhkiG9w0BAQEFAAOCAg8AMIICCgKCAgEAn1dxOo4OzYa4O1EJd0nhFI5QB/kXAJTHRI6C1J2Gz86BGe9+DD8R4vexG7/QnUvV+5887o+G4enlkDwJV1Pehq4i0n+X6VKIPg5cThCx6/o03bUkLWld7slhi3Hli/MaosZZuytdU1uCzQlGpaLB2TiTZbDImiVaykdfwl8V6AXP0Ab4wIcvPggl4qlwyPsBY6NODbP884BmL1ntdXfzecGst30FnAtm4w+PTo0I1T3FITYXaNuIJnKonD1xXaN4Ar/rvcpKpntxVyZQ2T1Lb7vlfYISqNF+1ugpTzKnI1z7xV7tSqXd2vs6Csy6yFN+QLWwMnGWuQkvrO1m+F7V85S9ECpbqn9qNtKl8gIQ7JeZBmBdLroW+4j1PDzBWmSWKB+gvRubVSTuoDR3VCtlI4G/Uh+ObF4UStbhKjr1SNCWJcrB1oF+wWBl8Bvozm4xflyyGDY47KCP/Fn9X5GHDNLQA9R0zqDKRumipp1UXswFuzH0I+gOuqSdZSsYID9XSVq6adcJ3rIMAcTuODcrPrJssOFKGFUbmY/VxbxMgYHI/07Zfdxoa+q0osWpofbMhLPZz9UuJFBCLsjgSckkSU02/4itmLm9e3lt6E/4q9McMCaS8+qrLWKG9wQtviC8zGynEXpxjEQE8WyrfeYKyXwZFCPB4rpTw1joJmGFeLUCAwEAAaOCAX4wggF6MBIGA1UdEwEB/wQIMAYBAf8CAQAwHQYDVR0OBBYEFEFOjmmd9G4l7HgUHH7XzR2Zz/lrMB8GA1UdIwQYMBaAFE4iVCAYlebjbuYP+vq5Eu0GF485MA4GA1UdDwEB/wQEAwIBhjAdBgNVHSUEFjAUBggrBgEFBQcDAQYIKwYBBQUHAwIwdAYIKwYBBQUHAQEEaDBmMCMGCCsGAQUFBzABhhdodHRwOi8vb2NzcC5kaWdpY2VydC5jbjA/BggrBgEFBQcwAoYzaHR0cDovL2NhY2VydHMuZGlnaWNlcnQuY24vRGlnaUNlcnRHbG9iYWxSb290RzIuY3J0MEAGA1UdHwQ5MDcwNaAzoDGGL2h0dHA6Ly9jcmwuZGlnaWNlcnQuY24vRGlnaUNlcnRHbG9iYWxSb290RzIuY3JsMD0GA1UdIAQ2MDQwCwYJYIZIAYb9bAIBMAcGBWeBDAEBMAgGBmeBDAECATAIBgZngQwBAgIwCAYGZ4EMAQIDMA0GCSqGSIb3DQEBCwUAA4IBAQAkpDVI+nCKnAEEpDfldytHXUYOr2ysaGeboE3d1KAN4Gt+eioRvgNdmDKbVFCYY0C6ErIXIvSGXafsprU2dclka/kmH+9U4q3v5Acx6KwcnEuYLN0QOtrlQ9s3Z4IbIzdYUv8IauXC27a3x99x2WMVxNu1KGJy0r1Z+Xya1adf9/e1LFj1CGdq9HfQ/HFWP2khzxQZ4u62sOHuZdPgtNidFOhQLC+25cNsPgqsaCrGLbSjzni7VN7NhAbTsLhA1oz41vHHB+q4ZzNlC01elmPBOtupe2HM/lqMA/J/nTxc718THdxpszFllAET1/lFEolnqihpUFPaPjRwU7yZIseS"
    private const val LOGIN_ROOT = "MIIEfjCCA2agAwIBAgIQD+Ayq4RNAzEGxQyOE8iwaDANBgkqhkiG9w0BAQsFADBhMQswCQYDVQQGEwJVUzEVMBMGA1UEChMMRGlnaUNlcnQgSW5jMRkwFwYDVQQLExB3d3cuZGlnaWNlcnQuY29tMSAwHgYDVQQDExdEaWdpQ2VydCBHbG9iYWwgUm9vdCBDQTAeFw0yNDAxMTgwMDAwMDBaFw0zMTExMDkyMzU5NTlaMGExCzAJBgNVBAYTAlVTMRUwEwYDVQQKEwxEaWdpQ2VydCBJbmMxGTAXBgNVBAsTEHd3dy5kaWdpY2VydC5jb20xIDAeBgNVBAMTF0RpZ2lDZXJ0IEdsb2JhbCBSb290IEcyMIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAuzfNNNx7a8myaJCtSnX/RrohCgiN9RlUyfuI2/Ou8jqJkTx65qsGGmvPrC3oXgkkRLpimn7Wo6h+4FR1IAWsULecYxpsMNzaHxmx1x7e/dfgy5SDN67sH0NO3Xss0r0upS/kqbitOtSZpLYl6ZtrAGCSYP9PIUkY92eQq2EGnI/yuum06ZIya7XzV+hdG82MHauVBJVJ8zUtluNJbd134/tJS7SsVQepj5WztCO7TG1F8PapspUwtP1MVYwnSlcUfIKdzXOS0xZKBgyMUNGPHgm+F6HmIcr9g+UQvIOlCsRnKPZzFBQ9RnbDhxSJITRNrw9FDKZJobq7nMWxM4MphQIDAQABo4IBMDCCASwwDwYDVR0TAQH/BAUwAwEB/zAdBgNVHQ4EFgQUTiJUIBiV5uNu5g/6+rkS7QYXjzkwHwYDVR0jBBgwFoAUA95QNVbRTLtm8KPiGxvDl7I90VUwDgYDVR0PAQH/BAQDAgGGMHQGCCsGAQUFBwEBBGgwZjAjBggrBgEFBQcwAYYXaHR0cDovL29jc3AuZGlnaWNlcnQuY24wPwYIKwYBBQUHMAKGM2h0dHA6Ly9jYWNlcnRzLmRpZ2ljZXJ0LmNuL0RpZ2lDZXJ0R2xvYmFsUm9vdENBLmNydDBABgNVHR8EOTA3MDWgM6Axhi9odHRwOi8vY3JsLmRpZ2ljZXJ0LmNuL0RpZ2lDZXJ0R2xvYmFsUm9vdENBLmNybDARBgNVHSAECjAIMAYGBFUdIAAwDQYJKoZIhvcNAQELBQADggEBAHRBl3jN7+XHBUK0dZnuhMdoNwD1nCROU3BTIh1TNzRI0bQ0m5+C/dCRzzlqoSAFHUlOi+OiDltWkXTzmQn6Z8bH5PFBy5sYpc/8cNPoSzhyqcpvvEZvv/Ivc0Up+dzma7vBDJC9WrMRUUlSFSQpkdXSmphDNkXJsgARmxzc18IN6LYMRiOWlY7RE2F900pPW60BvJHHNCX0bbSRj/QlbmVq8wuftBD++D+RS8K++ujpMjFBROyWfBX+woQDGsMazkmgulQdnZrdj476elOLaxRvrSgEorju1kJM7M65z2RUZrfzQYW/1rs8mRUXin6iEtad/Rv1ZI1WGYmWPyBmpbo="

    val socketFactory: SSLSocketFactory by lazy {
        val certificateFactory = CertificateFactory.getInstance("X.509")
        val pinned = listOf(LEAF, INTERMEDIATE, CROSS_ROOT, ROOT, LOGIN_LEAF, LOGIN_INTERMEDIATE, LOGIN_ROOT).map {
            certificateFactory.generateCertificate(ByteArrayInputStream(HttpUtil.b64Decode(it))) as X509Certificate
        }

        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        pinned.forEachIndexed { index, cert -> keyStore.setCertificateEntry("cbn-$index", cert) }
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
            val names = cert.subjectAlternativeNames
            if (names != null) {
                for (entry in names) {
                    if (entry.size >= 2 && entry[0] == 2) {
                        val name = entry[1] as? String ?: continue
                        if (isAllowedHost(name)) return true
                    }
                }
            }
            val subject = cert.subjectDN.name
            subject.contains("CN=*.5gtv.com.cn", ignoreCase = true) ||
                subject.contains("CN=*.10099.com.cn", ignoreCase = true)
        } catch (e: Exception) {
            false
        }
    }

    private fun isAllowedHost(name: String): Boolean {
        val lower = name.lowercase()
        return lower == "5gtv.com.cn" || lower.endsWith(".5gtv.com.cn") ||
            lower == "10099.com.cn" || lower.endsWith(".10099.com.cn")
    }

    private fun pinnedMatch(chain: Array<X509Certificate>, pinned: List<X509Certificate>): Boolean = try {
        chain.any { cert -> pinned.any { it.encoded.contentEquals(cert.encoded) } }
    } catch (e: Exception) {
        false
    }
}
