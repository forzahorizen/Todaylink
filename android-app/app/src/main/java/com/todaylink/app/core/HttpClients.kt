package com.todaylink.app.core

import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import java.util.concurrent.TimeUnit

/**
 * 全进程共享的 HTTP 基础设施（1.4.0）。
 *
 * 项目里原来有 **6 个独立 OkHttpClient**：ApiClient / RealtimeClient / RemoteImageStore /
 * UpdateChecker / UrbanDetector / AddressResolver。每个都自带一套 Dispatcher 线程池
 * 和 ConnectionPool —— 6 套意味着最多 6×5 条空闲连接、6 组线程，而它们连的其实是同一台服务器。
 * 对一台长期后台运行的手机来说，这是纯浪费。
 *
 * 这里只共享「调度器 + 连接池」，各客户端自己的超时 / 拦截器 / connectionSpecs 保持不动 ——
 * 超时是业务属性（上传要 60s，心跳只要 15s），混在一起早晚互相拖累。
 */
object HttpClients {
    /**
     * 统一调度：并发上限按「一台手机同时干几件事」定 —— 上传、拉消息、取图、健康检查，
     * 32 个请求足够，per-host 8 防止某一台服务器被自己的请求打满。
     */
    val dispatcher: Dispatcher = Dispatcher().apply {
        maxRequests = 32
        maxRequestsPerHost = 8
    }

    /** 统一连接池：5 条空闲连接保留 5 分钟，足够覆盖心跳间隔内的复用 */
    val connectionPool: ConnectionPool = ConnectionPool(5, 5, TimeUnit.MINUTES)
}
