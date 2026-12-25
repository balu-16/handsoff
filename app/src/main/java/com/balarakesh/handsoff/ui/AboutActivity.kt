// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot
// HandsOff: new file — About screen (replaces the old "Check for updates" menu entry).

package com.balarakesh.handsoff.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import com.balarakesh.handsoff.AppInfo
import com.balarakesh.handsoff.R

/**
 * HandsOff attribution screen: states the AirPilot origin + Apache-2.0 credit
 * (required by NOTICE) and links to the upstream repository. No update check.
 */
class AboutActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(UiKit.BG)
            isFillViewport = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(root, MATCH_PARENT, WRAP_CONTENT)
        UiKit.applySystemBarPadding(scroll, root, horizDp = 22, topExtraDp = 12, bottomExtraDp = 28)
        setContentView(scroll)

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, UiKit.dp(this@AboutActivity, 14))
        }
        header.addView(UiKit.backButton(this) { finish() }, LinearLayout.LayoutParams(UiKit.dp(this, 42), UiKit.dp(this, 42)))
        header.addView(
            UiKit.pageTitle(this, getString(R.string.about_title)).apply {
                textSize = 22f
                setPadding(UiKit.dp(this@AboutActivity, 12), 0, 0, 0)
            },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
        )
        root.addView(header)

        val card = UiKit.card(this)
        // HandsOff: app logo at the top of the About card.
        val logo = ImageView(this).apply {
            setImageResource(R.drawable.ic_handsoff_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        card.addView(
            logo,
            LinearLayout.LayoutParams(UiKit.dp(this, 96), UiKit.dp(this, 96)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = UiKit.dp(this@AboutActivity, 10)
            },
        )
        val version = AppInfo.installedVersionName(this)
        card.addView(UiKit.sectionTitle(this, "HandsOff" + if (version.isNotBlank()) " v$version" else ""))
        card.addView(
            UiKit.caption(this, getString(R.string.about_body)).apply {
                setPadding(0, UiKit.dp(this@AboutActivity, 8), 0, 0)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
        )
        root.addView(card)

        val openBtn = UiKit.pillButton(this, getString(R.string.about_open_upstream), primary = true).apply {
            setOnClickListener {
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(AppInfo.UPSTREAM_REPO_URL)))
                }
            }
        }
        root.addView(openBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }
}
