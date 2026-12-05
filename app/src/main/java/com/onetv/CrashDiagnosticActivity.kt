package com.onetv

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import kotlin.system.exitProcess

/**
 * Pure Android View diagnostic screen running in isolated `:crash_reporter` process.
 * Ensures that if any vendor ROM bug ever triggers an uncaught Throwable on a TV box without ADB,
 * the full diagnostic trace is displayed clearly on the TV screen with D-Pad restart buttons.
 */
class CrashDiagnosticActivity : Activity() {

    private var resetConfirmArmed = false

    private fun Int.dp(): Int = (this * resources.displayMetrics.density).toInt()

    private fun createTvButtonBackground(normalColor: Int, focusedColor: Int): StateListDrawable {
        val focused = GradientDrawable().apply {
            setColor(focusedColor)
            cornerRadius = 10.dp().toFloat()
            setStroke(2.dp(), Color.WHITE)
        }
        val normal = GradientDrawable().apply {
            setColor(normalColor)
            cornerRadius = 10.dp().toFloat()
            setStroke(1.dp(), Color.parseColor("#33FFFFFF"))
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_pressed), focused)
            addState(intArrayOf(), normal)
        }
    }

    private fun launchMainAndTerminateProcess() {
        val launch = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        startActivity(launch)
        finish()
        exitProcess(0)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Prefer full persisted trace file (main process only puts a 4KB Binder-safe preview in Intent)
        val traceText = runCatching {
            File(filesDir, "last_crash.txt").takeIf { it.isFile && it.length() > 0L }?.readText()
        }.getOrNull()
            ?: intent?.getStringExtra(EXTRA_TRACE)
            ?: "未知异常"

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0A0F1D"))
            setPadding(44.dp(), 32.dp(), 44.dp(), 32.dp())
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
            setPadding(0, 16.dp(), 0, 16.dp())
        }

        fun makeBtn(label: String, normalBg: Int, focusedBg: Int, marginEndDp: Int): Button {
            return Button(this).apply {
                text = label
                isAllCaps = false
                isFocusable = true
                isFocusableInTouchMode = true
                setTextColor(Color.WHITE)
                setPadding(18.dp(), 10.dp(), 18.dp(), 10.dp())
                background = createTvButtonBackground(normalBg, focusedBg)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = marginEndDp.dp()
                }
            }
        }

        val restartBtn = makeBtn(
            label = "重新启动应用",
            normalBg = Color.parseColor("#1D4ED8"),
            focusedBg = Color.parseColor("#2563EB"),
            marginEndDp = 12
        ).apply {
            setOnClickListener { launchMainAndTerminateProcess() }
        }
        btnRow.addView(restartBtn)

        val clearCacheBtn = makeBtn(
            label = "清理缓存并重启",
            normalBg = Color.parseColor("#1E293B"),
            focusedBg = Color.parseColor("#334155"),
            marginEndDp = 12
        ).apply {
            setOnClickListener {
                // Safe recovery: delete caches & search index only, keeping server credentials & watch history intact!
                runCatching {
                    val store = File(filesDir, "onetv_store")
                    File(store, "home_dashboard_cache.json").delete()
                    File(store, "search_index").deleteRecursively()
                    File(store, "scraped_shards").deleteRecursively()
                    cacheDir.deleteRecursively()
                }
                launchMainAndTerminateProcess()
            }
        }
        btnRow.addView(clearCacheBtn)

        val resetBtn = makeBtn(
            label = "重置全部设置并重启",
            normalBg = Color.parseColor("#7F1D1D"),
            focusedBg = Color.parseColor("#B91C1C"),
            marginEndDp = 0
        ).apply {
            setOnClickListener {
                if (!resetConfirmArmed) {
                    resetConfirmArmed = true
                    text = "再次确认：清空所有服务器与设置"
                } else {
                    runCatching { File(filesDir, "onetv_store").deleteRecursively() }
                    launchMainAndTerminateProcess()
                }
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
            setPadding(20.dp(), 18.dp(), 20.dp(), 18.dp())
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
