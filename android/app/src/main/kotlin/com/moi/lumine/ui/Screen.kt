package com.moi.lumine.ui

sealed class Screen(val route: String) {
    object Connect : Screen("connect")
    object Traffic : Screen("traffic")
    object Activity : Screen("activity")
    object Subscriptions : Screen("subscriptions")
    object Rules : Screen("rules")
    object RuleDetail : Screen("rule_detail/{type}") {
        fun createRoute(type: String) = "rule_detail/$type"
    }
    object Settings : Screen("settings")
    object Routing : Screen("routing")
    object AppRouting : Screen("app_routing")
    object Dns : Screen("dns")
}
