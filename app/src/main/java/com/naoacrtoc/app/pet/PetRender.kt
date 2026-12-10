package com.naoacrtoc.app.pet

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.TextView

/**
 * 桌宠视觉渲染件接口（独立化边界，用户拍板「桌宠要独立，后续优化成 3D」）。
 *
 * 契约：
 *  - [create] 在服务主线程调用，返回要挂 WindowManager 的 View；
 *    点击/长按等**行为**监听由宿主（PetService）在拿到 View 后自行附加——
 *    渲染件只负责「长什么样」，不决定「点它干什么」。
 *  - [showState] 在**任意线程**可调（内部 post 回主线程），用于气泡文案
 *    （IDLE/IN_CONVERSATION/SPEAKING 等）随管道状态演化。
 *  - 未来 3D 路线：实现 `SceneViewPetRender`（OpenGL/SceneView Surface 系），
 *    宿主侧零改动（本接口不变，ADR-001 服务装配点不变）。可见性、点击照样
 *    由 View 层提供（Surface 上的手势 → 单击/长按再封一层即可）。
 */
interface PetRender {

    /** 创建宠物视图（宿主在主线程调用一次；重复调用创建新实例亦可） */
    fun create(context: Context): View

    /** 更新状态文案（任意线程可调；主线程应用于 View） */
    fun showState(text: String)
}

/** 现行实现：文字气泡（TextView + pet_bubble_bg），与原 buildPetView 视觉完全一致 */
class TextBubblePetRender : PetRender {

    private var tv: TextView? = null
    private val main = Handler(Looper.getMainLooper())

    override fun create(context: Context): View = TextView(context).apply {
        text = context.getString(com.naoacrtoc.app.R.string.pet_idle)
        textSize = 13f
        gravity = Gravity.CENTER
        setBackgroundResource(com.naoacrtoc.app.R.drawable.pet_bubble_bg)
        setPadding(12, 12, 12, 12)
        isClickable = true
        isFocusable = false
        contentDescription = context.getString(com.naoacrtoc.app.R.string.pet_content_desc)
        tv = this
    }

    override fun showState(text: String) {
        main.post {
            // tv 是唯一有效引用；View 已移除时写入 detached TextView 无副作用
            tv?.text = text
        }
    }
}
