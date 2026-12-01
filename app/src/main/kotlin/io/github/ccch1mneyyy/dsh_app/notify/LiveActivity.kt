package io.github.ccch1mneyyy.dsh_app.notify

import android.content.Context
import android.graphics.drawable.Drawable

object LiveActivity {
    @Volatile var islandListener: (() -> Unit)? = null

    fun islandShows(context: Context): Boolean = false

    fun refresh(context: Context) {}

    fun setPhoneIcon(context: Context, label: String, icon: Drawable) {}
}
