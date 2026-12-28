package com.mustayot.recall

/**
 * 发音功能总开关（产品决策：默认关闭，保留全部发音代码/缓存/数据以备日后恢复）。
 *
 * 这个开关必须同时约束：UI 入口、学习队列（听音卡不产生）、后台任务（下载续跑/网络恢复/批量下载）、
 * 音频服务（不查询、不下载、不合成）。单改前端入口不算数。
 *
 * 生产环境（Android 设备）没有任何 JVM 系统属性，永远关闭；JVM 单元测试通过
 * `-Drecall.pronunciation.enabled=true` 打开，以便发音域回归测试保持原有口径。
 */
object AudioFeatureGate {
    const val PRONUNCIATION_ENABLED = false

    private val enabledOverride: Boolean =
        System.getProperty("recall.pronunciation.enabled", PRONUNCIATION_ENABLED.toString()).toBoolean()

    /** 运行时判据：所有需要「是否启用发音」的地方统一读它。 */
    val pronunciationEnabled: Boolean get() = enabledOverride
}
