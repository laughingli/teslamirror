package com.teslacast.app.util

import android.content.Context
import com.teslacast.app.R
import java.io.InputStream
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocketFactory
import javax.net.ssl.SSLSocketFactory

object SslUtil {

    private const val KEYSTORE_PASS = "teslacast"

    data class SslFactories(
        val serverSocketFactory: SSLServerSocketFactory,
        val socketFactory: SSLSocketFactory
    )

    fun createSslFactories(context: Context): SslFactories {
        val ks = KeyStore.getInstance("PKCS12")
        val inputStream: InputStream = context.resources.openRawResource(R.raw.keystore)
        inputStream.use {
            ks.load(it, KEYSTORE_PASS.toCharArray())
        }

        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, KEYSTORE_PASS.toCharArray())

        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(kmf.keyManagers, null, null)
        return SslFactories(
            serverSocketFactory = sslContext.serverSocketFactory,
            socketFactory = sslContext.socketFactory
        )
    }
}
