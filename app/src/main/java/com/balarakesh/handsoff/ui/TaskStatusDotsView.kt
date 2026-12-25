// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import com.balarakesh.handsoff.scheduler.TaskRunStatus

/**
 * Compact 7-slot horizontal run-history dot strip (inspired by modern automation dashboards).
 * Colors: Green = SUCCESS, Red = FAILED, Amber = PENDING_UNLOCK / SKIPPED_*,
 * Cyan = RUNNING, Dim Slate = unused slot.
 */
class TaskStatusDotsView(context: Context) : View(context) {
    private val slotCount = 7
    private var statuses: List<TaskRunStatus> = emptyList()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = UiKit.dp(context, 1).toFloat()
        color = 0x5522d3ee
    }

    fun setStatuses(recentNewestFirst: List<TaskRunStatus>) {
        // Render oldest → newest left-to-right so the rightmost filled dot is the latest run.
        statuses = recentNewestFirst.take(slotCount).reversed()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val dot = UiKit.dp(context, 8)
        val gap = UiKit.dp(context, 6)
        val desiredW = slotCount * dot + (slotCount - 1) * gap + UiKit.dp(context, 4)
        val desiredH = UiKit.dp(context, 14)
        setMeasuredDimension(resolveSize(desiredW, widthMeasureSpec), resolveSize(desiredH, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val r = UiKit.dp(context, 4).toFloat()
        val gap = UiKit.dp(context, 6).toFloat()
        val cy = height / 2f
        val startOffset = UiKit.dp(context, 2).toFloat() + r
        val emptySlots = (slotCount - statuses.size).coerceAtLeast(0)

        for (i in 0 until slotCount) {
            val cx = startOffset + i * (r * 2f + gap)
            val status = if (i < emptySlots) null else statuses[i - emptySlots]
            paint.color = when (status) {
                TaskRunStatus.SUCCESS -> UiKit.GREEN
                TaskRunStatus.FAILED -> UiKit.DANGER
                TaskRunStatus.RUNNING -> UiKit.CYAN
                TaskRunStatus.PENDING_UNLOCK,
                TaskRunStatus.SKIPPED_LOCKED,
                TaskRunStatus.SKIPPED_CONDITION,
                -> UiKit.AMBER
                TaskRunStatus.IDLE, null -> 0xff2a3040.toInt()
            }
            if (status == TaskRunStatus.RUNNING) {
                canvas.drawCircle(cx, cy, r + UiKit.dp(context, 2), ringPaint)
            }
            canvas.drawCircle(cx, cy, r, paint)
        }
    }
}
