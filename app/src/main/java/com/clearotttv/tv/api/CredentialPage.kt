package com.clearotttv.tv.api

/** 内置凭据管理页面，文件位于 src/main/resources/credential.html */
internal object CredentialPage {
    val html: String by lazy {
        val loaded = try {
            CredentialPage::class.java.classLoader
                ?.getResourceAsStream("credential.html")
                ?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() }
        } catch (e: Exception) {
            null
        }
        loaded ?: "<!doctype html><html><head><meta charset=\"utf-8\"><title>凭据管理</title></head>" +
            "<body><h3>凭据管理页面资源缺失</h3></body></html>"
    }
}
