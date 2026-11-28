package com.onetv

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File

/**
 * Pure Android View diagnostic screen running in isolated `:crash_reporter` process.
 * Ensures that if any vendor ROM bug ever triggers an uncaught Throwable on a TV box without ADB,
 * the full diagnostic trace is displayed clearly on the TV screen with D-Pad restart buttons.
 */
class CrashDiagnosticActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val traceText = intent?.getStringExtra(EXTRA_TRACE)
            ?: runCatching { File(filesDir, "last_crash.txt").readText() }.getOrNull()
            ?: "未知异常"

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0A0F1D"))
            setPadding(48, 36, 48, 36)
        }

        val header = TextView(this).apply {
            text = "OneTV 异常诊断报告 (请拍照发给开发者定位)"
            textSize = 20f
            setTextColor(Color.parseColor("#00E5A3"))
            typeface = Typeface.DEFAULT_BOLD
        }
        root.addView(header)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START
            setPadding(0, 20, 0, 20)
        }

        val restartBtn = Button(this).apply {
            text = "重新启动应用"
            isFocusable = true
            isFocusableInTouchMode = true
            setOnClickListener {
                val launch = Intent(this@CrashDiagnosticActivity, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                }
                startActivity(launch)
                finish()
            }
        }
        btnRow.addView(restartBtn)

        val resetBtn = Button(this).apply {
            text = "重置设置并重启"
            isFocusable = true
            setOnClickListener {
                runCatching { File(filesDir, "onetv_store").deleteRecursively() }
                val launch = Intent(this@CrashDiagnosticActivity, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                }
                startActivity(launch)
                finish()
            }
        }
        btnRow.addView(resetBtn)
        root.addView(btnRow)

        val scroll = ScrollView(this).apply {
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        val body = TextView(this).apply {
            text = traceText
            textSize = 12f
            setTextColor(Color.parseColor("#E2E8F0"))
            typeface = Typeface.MONOSPACE
            setPadding(24, 24, 24, 24)
            setBackgroundColor(Color.parseColor("#131C31"))
        }
        scroll.addView(body)
        root.addView(scroll)

        setContentView(root)
        restartBtn.requestFocus()
    }

    companion object {
        const val EXTRA_TRACE = "extra_crash_trace"
    }
}
