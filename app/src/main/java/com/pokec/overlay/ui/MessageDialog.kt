package com.pokec.overlay.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.TextView
import com.pokec.overlay.R

/** 特性说明等纯文本弹窗：返回一个可直接放进面板内宿主的内容 View。 */
object MessageDialog {
    fun build(
        context: Context,
        title: String,
        message: String,
        onClose: () -> Unit,
    ): View {
        val content = LayoutInflater.from(context).inflate(R.layout.dialog_message, null)
        content.findViewById<TextView>(R.id.message_title).text = title
        content.findViewById<TextView>(R.id.message_body).text = message
        content.findViewById<Button>(R.id.message_close).setOnClickListener { onClose() }
        return content
    }
}
