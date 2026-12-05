package com.screentranslator.app

import android.app.Activity
import android.os.Bundle
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Real scrollable text for exercising OCR, motion detection and overlay alignment. */
class DemoActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = ScrollView(this).apply { setBackgroundColor(Color.rgb(244, 248, 247)) }
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(20), dp(24), dp(32)) }
        root.addView(content)
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        content.addView(TextView(this).apply { text = "英文测试页"; textSize = 28f; setTypeface(null, Typeface.BOLD); setTextColor(Color.rgb(0, 105, 92)) })
        content.addView(TextView(this).apply { text = "开启翻译后打开本页。上下滑动，停下观察自动翻译；点小球可查看原文。"; textSize = 14f; setPadding(0, dp(12), 0, dp(20)) })
        content.addView(Button(this).apply { text = "返回设置"; setOnClickListener { finish() } })
        val passages = listOf(
            "A quieter way to explore" to "Take your time. Read a little, scroll a little, and discover something new. Translation should help you follow the story without getting in the way.",
            "Make room for small ideas" to "A notebook is a place to collect thoughts before they become plans. Write down one question that made you curious today.",
            "Travel at your own pace" to "The best route is not always the shortest. Stop at the little bakery, walk through the park, and ask someone about their favorite place in the city.",
            "A simple recipe" to "Wash the vegetables and cut them into small pieces. Heat a little olive oil, add the vegetables, and stir gently. Season to taste and serve warm.",
            "Keep the original meaning" to "A good translation preserves names, numbers, and the writer's intent. If a sentence is unclear, more context is often more helpful than a bigger dictionary.",
            "Build something useful" to "Start with a small working version. Test it in everyday situations. Pay attention to the moments when people hesitate, and improve those first.",
            "The next page" to "You have reached the end of the demo. Scroll back up to check whether repeated text is translated again from the session cache."
        )
        passages.forEachIndexed { index, (title, body) ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(20), dp(20), dp(24))
                background = GradientDrawable().apply { setColor(if (index % 2 == 0) Color.WHITE else Color.rgb(227, 243, 237)); cornerRadius = dp(18).toFloat() }
            }
            card.addView(TextView(this).apply { text = title; textSize = 22f; setTextColor(Color.rgb(20, 69, 58)); setTypeface(null, Typeface.BOLD) })
            card.addView(TextView(this).apply { text = body; textSize = 18f; setTextColor(Color.rgb(48, 62, 57)); setLineSpacing(dp(4).toFloat(), 1f); setPadding(0, dp(16), 0, 0) })
            content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(20) })
        }
        setContentView(root)
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
