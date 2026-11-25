package com.stambulo.tracker.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout

object ApiClient {
    val httpClient =
        HttpClient(OkHttp) {
            install(HttpTimeout)
        }
}
