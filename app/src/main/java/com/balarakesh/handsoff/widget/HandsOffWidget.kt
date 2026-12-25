// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import com.balarakesh.handsoff.R
import com.balarakesh.handsoff.service.AgentForegroundService

/** 1×1 Home Screen orb widget to start HandsOff with a single tap. */
class HandsOffWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        manager.updateAppWidget(ids, buildViews(context))
    }

    companion object {
        private const val PREF_OFFER = "widget_offer"

        fun markSessionCompleted(context: Context) {
            val prefs = context.getSharedPreferences("handsoff_settings", Context.MODE_PRIVATE)
            if (!prefs.contains(PREF_OFFER)) {
                prefs.edit().putBoolean(PREF_OFFER, true).apply()
            }
        }

        fun shouldOfferWidget(context: Context): Boolean {
            val prefs = context.getSharedPreferences("handsoff_settings", Context.MODE_PRIVATE)
            if (!prefs.getBoolean(PREF_OFFER, false)) return false
            val mgr = AppWidgetManager.getInstance(context)
            return mgr.isRequestPinAppWidgetSupported &&
                mgr.getAppWidgetIds(ComponentName(context, HandsOffWidget::class.java)).isEmpty()
        }

        fun requestPin(context: Context): Boolean {
            context.getSharedPreferences("handsoff_settings", Context.MODE_PRIVATE)
                .edit().putBoolean(PREF_OFFER, false).apply()
            val mgr = AppWidgetManager.getInstance(context)
            return mgr.isRequestPinAppWidgetSupported &&
                mgr.requestPinAppWidget(ComponentName(context, HandsOffWidget::class.java), null, null)
        }

        fun refresh(context: Context) {
            runCatching {
                val mgr = AppWidgetManager.getInstance(context)
                val comp = ComponentName(context, HandsOffWidget::class.java)
                mgr.updateAppWidget(comp, buildViews(context))
            }.onFailure {
                Log.w("HandsOff", "Could not refresh home screen widget", it)
            }
        }

        private fun buildViews(context: Context): RemoteViews {
            val live = AgentForegroundService.active != null
            val launch = Intent(context, WidgetStartActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            val pending = PendingIntent.getActivity(
                context,
                401,
                launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            return RemoteViews(context.packageName, R.layout.handsoff_widget).apply {
                setViewVisibility(R.id.widget_start, if (live) View.INVISIBLE else View.VISIBLE)
                setOnClickPendingIntent(R.id.widget_start, if (live) null else pending)
            }
        }
    }
}
