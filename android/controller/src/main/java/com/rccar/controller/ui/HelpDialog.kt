package com.rccar.controller.ui

import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.rccar.controller.core.Help
import com.rccar.controller.core.Profile
import com.rccar.controller.platform.Storage
import java.io.IOException

/**
 * Help / FAQ (help_window.py): the phone's own Markdown pages (assets/help_android) plus a page
 * generated from the profile. The PC pages in assets/help describe the PC program and are not shown.
 */
fun showHelp(context: Context, storage: Storage, profile: Profile, page: String? = null) {
    val pages = mutableListOf<Pair<String, String>>() // title, markdown
    for (name in storage.assetNames("help_android").filter { it.endsWith(".md", ignoreCase = true) }) {
        val text = try {
            storage.assetText("help_android/$name")
        } catch (e: IOException) {
            continue
        }
        val first = text.trimStart().lineSequence().firstOrNull()?.trimStart('#', ' ')?.trim().orEmpty()
        pages.add(first.ifEmpty { name.removeSuffix(".md") } to text)
    }
    pages.add(Help.PROFILE_PAGE_TITLE to Help.profileMarkdown(profile))

    val dialog = Dialog(context, android.R.style.Theme_Material_Light_NoActionBar)
    val web = WebView(context)
    web.settings.javaScriptEnabled = false
    web.settings.allowFileAccess = false
    web.webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val uri = request.url
            if (uri.scheme == "http" || uri.scheme == "https") {
                try {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri.toString())))
                } catch (e: ActivityNotFoundException) {
                    // no browser: stay on the page
                }
            }
            return true // the help is self-contained; never navigate away inside the dialog
        }
    }

    fun show(index: Int) {
        val markdown = pages.getOrNull(index)?.second ?: return
        web.loadDataWithBaseURL(null, Help.page(markdown), "text/html", "utf-8", null)
    }

    val start = page?.let { prefix -> pages.indexOfFirst { it.first.startsWith(prefix) } }?.takeIf { it >= 0 } ?: 0
    val spinner = context.spinner(pages.map { it.first }, start) { show(it) }

    val top = context.horizontal(context.dp(4))
    top.setBackgroundColor(Palette.PANEL)
    top.add(spinner, 0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    top.add(context.button("Закрыть") { dialog.dismiss() })

    val root = context.vertical()
    root.add(top)
    root.add(web, MATCH, 0, 1f)
    dialog.setContentView(root, ViewGroup.LayoutParams(MATCH, MATCH))
    dialog.setOnDismissListener {
        (web.parent as? ViewGroup)?.removeView(web)
        web.destroy()
    }
    show(start)
    dialog.show()
    // Keep the views clear of the status / navigation bars when the system draws edge-to-edge.
    root.setOnApplyWindowInsetsListener { v, insets ->
        @Suppress("DEPRECATION")
        v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
        insets
    }
    root.requestApplyInsets()
}
