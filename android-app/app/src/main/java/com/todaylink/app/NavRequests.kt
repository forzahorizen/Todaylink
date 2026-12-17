package com.todaylink.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 跨界面导航请求：通知点一下要把用户带到聊天 tab。
 * Activity 收到 Intent 后写这里，导航层消费掉。
 */
object NavRequests {

    const val EXTRA_ROUTE = "todaylink.route"

    private val _route = MutableStateFlow<String?>(null)
    val route: StateFlow<String?> = _route.asStateFlow()

    fun request(route: String) {
        _route.value = route
    }

    fun consume() {
        _route.value = null
    }
}
