package com.subtitulos.live

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.*

class MainActivity : Activity() {
    private lateinit var sp: Spinner

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        sp = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, LANGS.keys.toList())
        }
        val info = TextView(this).apply { text = "Idioma del audio que querés traducir:"; gravity = Gravity.CENTER }
        val go = Button(this).apply { text = "Iniciar subtítulos"; setOnClickListener { startCapture() } }
        val stop = Button(this).apply {
            text = "Detener"
            setOnClickListener { stopService(Intent(this@MainActivity, CaptureService::class.java)) }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(48, 48, 48, 48)
            listOf(info, sp, go, stop).forEach { addView(it) }
        })
    }

    private fun startCapture() {
        if (!Settings.canDrawOverlays(this)) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS), 0)
            return
        }
        startActivityForResult(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent(), 1)
    }

    override fun onRequestPermissionsResult(rq: Int, p: Array<out String>, r: IntArray) {
        super.onRequestPermissionsResult(rq, p, r)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startCapture()
    }

    override fun onActivityResult(rq: Int, rc: Int, d: Intent?) {
        super.onActivityResult(rq, rc, d)
        if (rq == 1 && rc == RESULT_OK && d != null) {
            startForegroundService(
                Intent(this, CaptureService::class.java)
                    .putExtra("rc", rc).putExtra("data", d).putExtra("lang", sp.selectedItem as String)
            )
            moveTaskToBack(true)
        }
    }
}
