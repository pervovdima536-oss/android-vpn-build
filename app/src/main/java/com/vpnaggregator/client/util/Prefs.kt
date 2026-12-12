package com.vpnaggregator.client.util

import android.content.Context

object Prefs {
    private const val FILE = "vpn_aggregator_prefs"

    // >>> DEFAULT SUBSCRIPTION URL <<<
    // Change this constant to your permanent domain when deploying your own server.
    // The demo sandbox URL is temporary.
    const val DEFAULT_SUBSCRIPTION_URL =
        "https://8000-izcgdjmgtbl1gbrwkijq7.e2b.app/api/v1/subscription?format=base64"

    // Alternative JSON endpoint (used automatically when URL contains "format=json"
    // or when metadata is preferred):
    const val DEFAULT_SUBSCRIPTION_JSON_URL =
        "https://8000-izcgdjmgtbl1gbrwkijq7.e2b.app/api/v1/subscription?format=json&limit=50"

    private const val KEY_SUB_URL = "subscription_url"
    private const val KEY_SELECTED_NODE_ID = "selected_node_id"
    private const val KEY_LAST_GOOD_NODE_ID = "last_good_node_id"

    private fun prefs(context: Context) =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun getSubscriptionUrl(context: Context): String {
        return prefs(context).getString(KEY_SUB_URL, DEFAULT_SUBSCRIPTION_URL)
            ?: DEFAULT_SUBSCRIPTION_URL
    }

    fun setSubscriptionUrl(context: Context, url: String) {
        prefs(context).edit().putString(KEY_SUB_URL, url.trim()).apply()
    }

    fun getSelectedNodeId(context: Context): String? =
        prefs(context).getString(KEY_SELECTED_NODE_ID, null)

    fun setSelectedNodeId(context: Context, id: String?) {
        prefs(context).edit().putString(KEY_SELECTED_NODE_ID, id).apply()
    }

    fun getLastGoodNodeId(context: Context): String? =
        prefs(context).getString(KEY_LAST_GOOD_NODE_ID, null)

    fun setLastGoodNodeId(context: Context, id: String?) {
        prefs(context).edit().putString(KEY_LAST_GOOD_NODE_ID, id).apply()
    }
}
