package com.clearotttv.tv

import android.app.Activity
import android.net.Uri
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.Toast
import android.widget.VideoView
import com.clearotttv.tv.api.ApiForegroundService
import com.clearotttv.tv.provider.ChannelCatalog
import java.net.URLEncoder

/**
 * lite 版（安卓 4.3+）：不依赖 AndroidX/Media3，使用系统 VideoView 播放本地清流
 */
class MainActivity : Activity() {

    private lateinit var videoView: VideoView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        ApiForegroundService.start(this)

        videoView = findViewById(R.id.player_view)
        videoView.setOnErrorListener { _, _, _ ->
            Toast.makeText(this@MainActivity, "播放失败", Toast.LENGTH_SHORT).show()
            true
        }

        val channels = ChannelCatalog.orderedEntries()
        findViewById<ListView>(R.id.channel_list).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_list_item_1,
                channels.map { "[${it.group}] ${it.name} · ${it.providerGroup}" },
            )
            setOnItemClickListener { _, _, pos, _ ->
                val ch = channels[pos]
                val url = "http://127.0.0.1:${ApiForegroundService.PORT}" +
                    "/api/${ch.module}/video.m3u8?vodId=" +
                    URLEncoder.encode(ch.vodId, "UTF-8")
                videoView.setVideoURI(Uri.parse(url))
                videoView.start()
            }
        }
    }

    override fun onDestroy() {
        videoView.stopPlayback()
        super.onDestroy()
    }
}
