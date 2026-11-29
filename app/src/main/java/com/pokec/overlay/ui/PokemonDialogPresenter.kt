package com.pokec.overlay.ui

import android.view.View

/**
 * 卡片弹窗宿主抽象：悬浮面板在面板内容内部提供宿主（随面板一起旋转/横屏），
 * 避免使用独立的 Dialog 窗口导致竖屏下弹窗方向与面板不一致。
 */
interface PokemonDialogPresenter {
    fun show(content: View)
    fun dismiss()
}
