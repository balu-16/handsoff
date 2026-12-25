// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.ui

import android.os.Bundle
import android.text.format.DateUtils
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import com.balarakesh.handsoff.R
import com.balarakesh.handsoff.memory.FactSource
import com.balarakesh.handsoff.memory.MemoryDatabase
import com.balarakesh.handsoff.memory.MemoryEngine
import com.balarakesh.handsoff.providers.ProviderStore

/**
 * Transparent on-device Memory & Learning manager.
 * Lets users inspect, add, pin, edit, delete, or clear everything HandsOff remembers.
 */
class MemoryActivity : ComponentActivity() {
    private enum class Tab { FACTS, PLAYBOOKS, EPISODES }

    private lateinit var store: ProviderStore
    private lateinit var memory: MemoryEngine
    private lateinit var listContainer: LinearLayout
    private lateinit var tabFactsBtn: TextView
    private lateinit var tabPlaybooksBtn: TextView
    private lateinit var tabEpisodesBtn: TextView
    private lateinit var summaryLabel: TextView
    private var activeTab = Tab.FACTS

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = ProviderStore(this)
        memory = MemoryEngine(MemoryDatabase(this))

        val scroll = ScrollView(this).apply {
            setBackgroundColor(UiKit.BG)
            isFillViewport = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(root, MATCH_PARENT, WRAP_CONTENT)
        UiKit.applySystemBarPadding(scroll, root, horizDp = 22, topExtraDp = 12, bottomExtraDp = 28)

        // Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, UiKit.dp(this@MemoryActivity, 14))
        }
        header.addView(UiKit.backButton(this) { finish() }, LinearLayout.LayoutParams(UiKit.dp(this, 42), UiKit.dp(this, 42)))
        header.addView(
            UiKit.pageTitle(this, getString(R.string.memory_title)).apply {
                textSize = 22f
                setPadding(UiKit.dp(this@MemoryActivity, 12), 0, 0, 0)
            },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
        )
        root.addView(header)

        // Master toggle card
        val toggleCard = UiKit.card(this)
        val cfg = store.load()
        val memSwitch = Switch(this).apply {
            text = "Enable on-device memory & learning"
            setTextColor(UiKit.TEXT)
            textSize = 15f
            isChecked = cfg.memoryEnabled
            setOnCheckedChangeListener { _, checked ->
                store.save(store.load().copy(memoryEnabled = checked))
                Toast.makeText(
                    this@MemoryActivity,
                    if (checked) "Memory enabled" else "Memory paused",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
        toggleCard.addView(memSwitch)
        summaryLabel = UiKit.caption(this, "Stored privately on this phone. Passwords, OTPs, and banking apps are never saved.")
        toggleCard.addView(summaryLabel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            topMargin = UiKit.dp(this@MemoryActivity, 6)
        })
        root.addView(toggleCard)

        // Action row
        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, UiKit.dp(this@MemoryActivity, 14))
        }
        val addBtn = UiKit.pillButton(this, "Add preference", primary = true).apply {
            minHeight = UiKit.dp(this@MemoryActivity, 44)
            textSize = 13.5f
            setOnClickListener { promptAddFact() }
        }
        val clearBtn = UiKit.pillButton(this, "Clear all", primary = false, ink = UiKit.DANGER).apply {
            minHeight = UiKit.dp(this@MemoryActivity, 44)
            textSize = 13.5f
            setOnClickListener { confirmClearAll() }
        }
        actionsRow.addView(addBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
            marginEnd = UiKit.dp(this@MemoryActivity, 8)
        })
        actionsRow.addView(clearBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        root.addView(actionsRow)

        // Segmented tabs
        val tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = UiKit.roundedBg(this@MemoryActivity, UiKit.SURFACE, 999, UiKit.BORDER)
            setPadding(UiKit.dp(this@MemoryActivity, 4), UiKit.dp(this@MemoryActivity, 4), UiKit.dp(this@MemoryActivity, 4), UiKit.dp(this@MemoryActivity, 4))
        }
        tabFactsBtn = tabView("Preferences") { switchTab(Tab.FACTS) }
        tabPlaybooksBtn = tabView("Playbooks") { switchTab(Tab.PLAYBOOKS) }
        tabEpisodesBtn = tabView("Recent") { switchTab(Tab.EPISODES) }
        tabBar.addView(tabFactsBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        tabBar.addView(tabPlaybooksBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        tabBar.addView(tabEpisodesBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        root.addView(tabBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            bottomMargin = UiKit.dp(this@MemoryActivity, 14)
        })

        listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(listContainer, MATCH_PARENT, WRAP_CONTENT)

        setContentView(scroll)
        render()
    }

    private fun tabView(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        gravity = Gravity.CENTER
        textSize = 13f
        setPadding(UiKit.dp(this@MemoryActivity, 8), UiKit.dp(this@MemoryActivity, 9), UiKit.dp(this@MemoryActivity, 8), UiKit.dp(this@MemoryActivity, 9))
        setOnClickListener { onClick() }
    }

    private fun switchTab(tab: Tab) {
        activeTab = tab
        render()
    }

    private fun styleTab(view: TextView, selected: Boolean) {
        view.setTextColor(if (selected) UiKit.CTA_INK else UiKit.MUTED)
        view.background = if (selected) UiKit.roundedBg(this, UiKit.CTA_FILL, 999, 0) else null
    }

    private fun render() {
        styleTab(tabFactsBtn, activeTab == Tab.FACTS)
        styleTab(tabPlaybooksBtn, activeTab == Tab.PLAYBOOKS)
        styleTab(tabEpisodesBtn, activeTab == Tab.EPISODES)

        val snap = memory.snapshot()
        val fCount = snap.facts.size
        val pCount = snap.playbooks.size
        val eCount = snap.episodes.size
        val fLabel = if (fCount == 1) "preference" else "preferences"
        val pLabel = if (pCount == 1) "learned app playbook" else "learned app playbooks"
        val eLabel = if (eCount == 1) "recent task" else "recent tasks"
        summaryLabel.text = "$fCount $fLabel · $pCount $pLabel · $eCount $eLabel. Stored privately on this phone."
        listContainer.removeAllViews()

        when (activeTab) {
            Tab.FACTS -> {
                if (snap.facts.isEmpty()) {
                    addEmpty("No preferences yet. Tap Add preference or say \"Remember that ...\" / \"افتكر إن ...\" during a task.")
                    return
                }
                snap.facts.forEach { fact ->
                    val card = UiKit.card(this)
                    val topRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    topRow.addView(
                        TextView(this).apply {
                            text = fact.text
                            setTextColor(UiKit.TEXT)
                            textSize = 15f
                        },
                        LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
                    )
                    if (fact.pinned) {
                        topRow.addView(UiKit.badge(this, "Pinned", 0x3322d3ee, UiKit.CYAN))
                    }
                    card.addView(topRow)

                    val meta = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, UiKit.dp(this@MemoryActivity, 10), 0, 0)
                    }
                    val srcLabel = if (fact.source == FactSource.USER) "Saved by you" else "Learned"
                    meta.addView(UiKit.caption(this, srcLabel), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                    meta.addView(miniLink(if (fact.pinned) "Unpin" else "Pin", UiKit.CYAN) {
                        memory.togglePinFact(fact.id); render()
                    })
                    meta.addView(miniLink("Delete", UiKit.DANGER) {
                        memory.deleteFact(fact.id); render()
                    })
                    card.addView(meta)
                    listContainer.addView(card)
                }
            }
            Tab.PLAYBOOKS -> {
                if (snap.playbooks.isEmpty()) {
                    addEmpty("No learned app paths yet. Complete a task in any app and HandsOff saves the winning shortcut automatically.")
                    return
                }
                snap.playbooks.forEach { pb ->
                    val card = UiKit.card(this)
                    val head = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    head.addView(
                        UiKit.sectionTitle(this, pb.taskExample.ifBlank { pb.appPackage }),
                        LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
                    )
                    val conf = (pb.confidence * 100).toInt()
                    head.addView(UiKit.badge(this, "$conf% ok", 0x3322c55e, UiKit.GREEN))
                    card.addView(head)
                    card.addView(UiKit.caption(this, "${pb.appPackage} · ${pb.steps.joinToString(" → ")}"))
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.END
                        setPadding(0, UiKit.dp(this@MemoryActivity, 8), 0, 0)
                    }
                    row.addView(miniLink("Delete", UiKit.DANGER) {
                        memory.deletePlaybook(pb.id); render()
                    })
                    card.addView(row)
                    listContainer.addView(card)
                }
            }
            Tab.EPISODES -> {
                if (snap.episodes.isEmpty()) {
                    addEmpty("No recent tasks recorded yet.")
                    return
                }
                snap.episodes.forEach { ep ->
                    val card = UiKit.card(this)
                    val head = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    head.addView(
                        TextView(this).apply {
                            text = ep.task
                            setTextColor(UiKit.TEXT)
                            textSize = 14.5f
                        },
                        LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
                    )
                    head.addView(
                        UiKit.badge(
                            this,
                            if (ep.success) "Done" else "Stopped",
                            if (ep.success) 0x3322c55e else 0x33f59e0b,
                            if (ep.success) UiKit.GREEN else UiKit.AMBER,
                        ),
                    )
                    card.addView(head)
                    val ago = DateUtils.getRelativeTimeSpanString(ep.at, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
                    card.addView(UiKit.caption(this, "${ep.outcome} · $ago"))
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.END
                        setPadding(0, UiKit.dp(this@MemoryActivity, 6), 0, 0)
                    }
                    row.addView(miniLink("Delete", UiKit.DANGER) {
                        memory.deleteEpisode(ep.id); render()
                    })
                    card.addView(row)
                    listContainer.addView(card)
                }
            }
        }
    }

    private fun miniLink(label: String, color: Int, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        setTextColor(color)
        textSize = 13f
        setPadding(UiKit.dp(this@MemoryActivity, 14), UiKit.dp(this@MemoryActivity, 6), UiKit.dp(this@MemoryActivity, 4), UiKit.dp(this@MemoryActivity, 6))
        setOnClickListener { onClick() }
    }

    private fun addEmpty(text: String) {
        val box = UiKit.card(this)
        box.addView(UiKit.caption(this, text).apply { gravity = Gravity.CENTER })
        listContainer.addView(box)
    }

    private fun promptAddFact() {
        DarkSheets.showInputSheet(
            context = this,
            title = "Add preference",
            hint = "e.g. Always reply in Egyptian Arabic",
            saveLabel = "Save",
        ) { raw ->
            val saved = memory.addFact(raw, source = FactSource.USER, pinned = false)
            if (saved == null) {
                Toast.makeText(this, "Skipped (empty or looks sensitive)", Toast.LENGTH_SHORT).show()
            }
            render()
        }
    }

    private fun confirmClearAll() {
        DarkSheets.showConfirmSheet(
            context = this,
            title = "Clear all memory?",
            message = "This removes all saved preferences, learned app playbooks, and recent task history from this phone.",
            confirmLabel = "Clear all",
            destructive = true,
        ) {
            memory.clearAll()
            render()
        }
    }
}
