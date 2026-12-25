// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package com.balarakesh.handsoff.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.balarakesh.handsoff.R

/**
 * Custom Dark OLED bottom sheets matching HandsOff's design system (`#111318`, `#232836` hairline,
 * full edge-to-edge bottom navigation bar + IME insets, live search filtering).
 * Replaces stock Android `Spinner`, `PopupMenu`, and white `AlertDialog` popups everywhere.
 */
internal object DarkSheets {
    data class SheetOption(
        val id: String,
        val title: String,
        val subtitle: String? = null,
        val badge: String? = null,
        val badgeColor: Int = UiKit.CYAN,
        val badgeBg: Int = 0x2622d3ee,
        val destructive: Boolean = false,
        val iconRes: Int = 0,
        val iconTint: Int = UiKit.CYAN,
        val disabled: Boolean = false,
    )

    private fun newSheetDialog(context: Context): Dialog = Dialog(context).apply {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setCanceledOnTouchOutside(true)
        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            setDimAmount(0.68f)
        }
    }

    /**
     * Must be called AFTER `setContentView()` (and `show()`) so Android's Dialog
     * window doesn't shrink-wrap the bottom sheet into a narrow center column.
     */
    private fun showFullWidthSheet(dialog: Dialog, shell: LinearLayout) {
        val screenW = shell.context.resources.displayMetrics.widthPixels
        shell.minimumWidth = screenW
        dialog.setContentView(shell, android.view.ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            decorView.setPadding(0, 0, 0, 0)
            setLayout(MATCH_PARENT, WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
            attributes = attributes.apply {
                width = MATCH_PARENT
                height = WRAP_CONTENT
                gravity = Gravity.BOTTOM
                horizontalMargin = 0f
            }
        }
        shell.requestApplyInsets()
    }

    private fun sheetShell(context: Context, title: String, subtitle: String? = null): Pair<LinearLayout, LinearLayout> {
        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(UiKit.SURFACE)
                val r = UiKit.dp(context, 24).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setStroke(maxOf(1, UiKit.dp(context, 1)), UiKit.BORDER)
            }
            val hPad = UiKit.dp(context, 20)
            val topPad = UiKit.dp(context, 12)
            val botPad = UiKit.dp(context, 20)
            setPadding(hPad, topPad, hPad, botPad)
            setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.ime(),
                )
                v.setPadding(hPad + bars.left, topPad, hPad + bars.right, botPad + bars.bottom)
                insets
            }
        }

        // Subtle drag handle
        val handle = View(context).apply {
            background = UiKit.roundedBg(context, 0xff3b4252.toInt(), 999, 0)
        }
        outer.addView(
            handle,
            LinearLayout.LayoutParams(UiKit.dp(context, 38), UiKit.dp(context, 4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = UiKit.dp(context, 14)
            },
        )

        outer.addView(
            TextView(context).apply {
                text = title
                setTextColor(UiKit.TEXT)
                textSize = 18f
                letterSpacing = -0.015f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            },
        )
        if (!subtitle.isNullOrBlank()) {
            outer.addView(
                UiKit.caption(context, subtitle).apply {
                    setPadding(0, UiKit.dp(context, 4), 0, 0)
                },
            )
        }

        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, UiKit.dp(context, 14), 0, 0)
        }
        outer.addView(body, MATCH_PARENT, WRAP_CONTENT)
        return outer to body
    }

    /** Displays a searchable Dark OLED picker sheet for providers, models, or any option list. */
    fun showPickerSheet(
        context: Context,
        title: String,
        subtitle: String? = null,
        options: List<SheetOption>,
        selectedId: String? = null,
        searchable: Boolean = options.size >= 6,
        searchHint: String = "Search models…",
        onSelect: (SheetOption) -> Unit,
    ) {
        val dialog = newSheetDialog(context)
        val (shell, body) = sheetShell(context, title, subtitle)

        val listContainer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val maxListHeight = (context.resources.displayMetrics.heightPixels * 0.52f).toInt()
        val scroll = object : ScrollView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(
                    widthMeasureSpec,
                    MeasureSpec.makeMeasureSpec(maxListHeight, MeasureSpec.AT_MOST),
                )
            }
        }.apply {
            isVerticalScrollBarEnabled = true
            addView(listContainer, MATCH_PARENT, WRAP_CONTENT)
        }

        fun renderItems(query: String) {
            listContainer.removeAllViews()
            val q = query.trim().lowercase()
            val filtered = if (q.isEmpty()) {
                options
            } else {
                options.filter {
                    it.title.lowercase().contains(q) ||
                        it.id.lowercase().contains(q) ||
                        it.subtitle.orEmpty().lowercase().contains(q)
                }
            }
            if (filtered.isEmpty()) {
                listContainer.addView(
                    UiKit.caption(context, "No matches for \"$query\"").apply {
                        gravity = Gravity.CENTER
                        setPadding(0, UiKit.dp(context, 24), 0, UiKit.dp(context, 24))
                    },
                )
                return
            }
            filtered.forEach { opt ->
                val isSelected = opt.id == selectedId
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = UiKit.roundedBg(
                        context,
                        if (isSelected) 0x263b82f6 else UiKit.SURFACE_ALT,
                        14,
                        if (isSelected) 0x803b82f6.toInt() else UiKit.BORDER,
                    )
                    val px = UiKit.dp(context, 14)
                    val py = UiKit.dp(context, 12)
                    setPadding(px, py, px, py)
                    alpha = if (opt.disabled) 0.72f else 1f
                    setOnClickListener {
                        dialog.dismiss()
                        onSelect(opt)
                    }
                }

                if (opt.iconRes != 0) {
                    val iconWrap = LinearLayout(context).apply {
                        gravity = Gravity.CENTER
                        val tintBg = (opt.iconTint and 0x00ffffff) or 0x1f000000
                        val tintBorder = (opt.iconTint and 0x00ffffff) or 0x38000000
                        background = UiKit.roundedBg(context, tintBg, 10, tintBorder)
                        addView(
                            ImageView(context).apply {
                                setImageResource(opt.iconRes)
                                imageTintList = android.content.res.ColorStateList.valueOf(opt.iconTint)
                                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                            },
                            LinearLayout.LayoutParams(UiKit.dp(context, 18), UiKit.dp(context, 18)),
                        )
                    }
                    row.addView(
                        iconWrap,
                        LinearLayout.LayoutParams(UiKit.dp(context, 34), UiKit.dp(context, 34)).apply {
                            marginEnd = UiKit.dp(context, 12)
                        },
                    )
                }

                val textCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
                val titleRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                titleRow.addView(
                    TextView(context).apply {
                        text = opt.title
                        setTextColor(if (opt.destructive) UiKit.DANGER else UiKit.TEXT)
                        textSize = 14.5f
                        typeface = if (isSelected) Typeface.create("sans-serif-medium", Typeface.BOLD) else Typeface.DEFAULT
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
                )
                if (!opt.badge.isNullOrBlank()) {
                    titleRow.addView(
                        UiKit.badge(context, opt.badge, opt.badgeBg, opt.badgeColor),
                        LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                            marginStart = UiKit.dp(context, 8)
                        },
                    )
                }
                textCol.addView(titleRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

                if (!opt.subtitle.isNullOrBlank()) {
                    textCol.addView(
                        UiKit.caption(context, opt.subtitle).apply {
                            textSize = 12.5f
                            maxLines = 2
                            ellipsize = TextUtils.TruncateAt.END
                            setPadding(0, UiKit.dp(context, 2), 0, 0)
                        },
                        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
                    )
                }
                row.addView(textCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

                if (isSelected) {
                    row.addView(
                        ImageView(context).apply {
                            setImageResource(R.drawable.ic_check)
                            contentDescription = "Selected"
                        },
                        LinearLayout.LayoutParams(UiKit.dp(context, 20), UiKit.dp(context, 20)).apply {
                            marginStart = UiKit.dp(context, 10)
                        },
                    )
                }

                listContainer.addView(
                    row,
                    LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                        bottomMargin = UiKit.dp(context, 8)
                    },
                )
            }
        }

        if (searchable) {
            val search = UiKit.field(context, searchHint).apply {
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                    override fun afterTextChanged(s: Editable?) = renderItems(s?.toString().orEmpty())
                })
            }
            body.addView(search)
        }

        body.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        renderItems("")
        showFullWidthSheet(dialog, shell)
    }

    /** Displays a sleek Dark OLED action menu sheet (replaces stock Android `PopupMenu`). */
    fun showMenuSheet(
        context: Context,
        title: String,
        items: List<SheetOption>,
        onSelect: (SheetOption) -> Unit,
    ) {
        showPickerSheet(
            context = context,
            title = title,
            options = items,
            searchable = false,
            onSelect = onSelect,
        )
    }

    /** Displays a Dark OLED confirmation sheet (replaces white `AlertDialog`). */
    fun showConfirmSheet(
        context: Context,
        title: String,
        message: String,
        confirmLabel: String,
        destructive: Boolean = false,
        cancelLabel: String = "Cancel",
        onCancel: (() -> Unit)? = null,
        onConfirm: () -> Unit,
    ) {
        val dialog = newSheetDialog(context)
        val (shell, body) = sheetShell(context, title, message)
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val cancelBtn = UiKit.pillButton(context, cancelLabel, primary = false).apply {
            setOnClickListener {
                dialog.dismiss()
                onCancel?.invoke()
            }
        }
        val confirmBtn = UiKit.pillButton(
            context,
            confirmLabel,
            primary = !destructive,
            fill = if (destructive) UiKit.DANGER else UiKit.CTA_FILL,
            ink = if (destructive) Color.WHITE else UiKit.CTA_INK,
            strokeColor = 0,
        ).apply {
            setOnClickListener {
                dialog.dismiss()
                onConfirm()
            }
        }
        row.addView(cancelBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
            marginEnd = UiKit.dp(context, 10)
        })
        row.addView(confirmBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        body.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        showFullWidthSheet(dialog, shell)
    }

    /** Displays a Dark OLED text input sheet (replaces white `AlertDialog` with `EditText`). */
    fun showInputSheet(
        context: Context,
        title: String,
        hint: String,
        saveLabel: String = "Save",
        onSave: (String) -> Unit,
    ) {
        val dialog = newSheetDialog(context)
        val (shell, body) = sheetShell(context, title)
        val input = UiKit.field(context, hint)
        body.addView(input)
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val cancelBtn = UiKit.pillButton(context, "Cancel", primary = false).apply {
            setOnClickListener { dialog.dismiss() }
        }
        val saveBtn = UiKit.pillButton(context, saveLabel, primary = true).apply {
            setOnClickListener {
                dialog.dismiss()
                onSave(input.text.toString())
            }
        }
        row.addView(cancelBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
            marginEnd = UiKit.dp(context, 10)
        })
        row.addView(saveBtn, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        body.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        showFullWidthSheet(dialog, shell)
    }

    data class GridOption(
        val id: String,
        val iconRes: Int,
        val title: String,
        val subtitle: String = "",
        val accentColor: Int = UiKit.CYAN,
    )

    private fun tintedIconBox(
        context: Context,
        iconRes: Int,
        accentColor: Int,
        boxDp: Int,
        iconDp: Int,
    ): LinearLayout = LinearLayout(context).apply {
        gravity = Gravity.CENTER
        val tintBg = (accentColor and 0x00ffffff) or 0x1f000000
        val tintBorder = (accentColor and 0x00ffffff) or 0x3a000000
        background = UiKit.roundedBg(context, tintBg, 10, tintBorder)
        addView(
            ImageView(context).apply {
                setImageResource(iconRes)
                imageTintList = android.content.res.ColorStateList.valueOf(accentColor)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LinearLayout.LayoutParams(UiKit.dp(context, iconDp), UiKit.dp(context, iconDp)),
        )
    }

    private fun buildHeroBannerCard(
        context: Context,
        dialog: Dialog,
        opt: GridOption,
        onSelect: (String) -> Unit,
    ): LinearLayout {
        val fill = (opt.accentColor and 0x00ffffff) or 0x1c000000
        val stroke = (opt.accentColor and 0x00ffffff) or 0x4d000000
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(fill)
                cornerRadius = UiKit.dp(context, 16).toFloat()
                setStroke(maxOf(1, UiKit.dp(context, 1)), stroke)
            }
            setPadding(UiKit.dp(context, 14), UiKit.dp(context, 12), UiKit.dp(context, 14), UiKit.dp(context, 12))
            setOnClickListener {
                dialog.dismiss()
                onSelect(opt.id)
            }
            addView(
                tintedIconBox(context, opt.iconRes, opt.accentColor, 38, 20),
                LinearLayout.LayoutParams(UiKit.dp(context, 38), UiKit.dp(context, 38)).apply {
                    marginEnd = UiKit.dp(context, 12)
                },
            )
            val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            col.addView(
                TextView(context).apply {
                    text = opt.title
                    setTextColor(UiKit.TEXT)
                    textSize = 15f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
            )
            if (opt.subtitle.isNotBlank()) {
                col.addView(
                    UiKit.caption(context, opt.subtitle).apply {
                        textSize = 12f
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    },
                )
            }
            addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(
                TextView(context).apply {
                    text = "›"
                    setTextColor(opt.accentColor)
                    textSize = 22f
                },
            )
        }
    }

    /** Displays a compact Dark OLED 2-column Bento grid menu with crisp vector icons. */
    fun showGridMenuSheet(
        context: Context,
        title: String,
        hero: GridOption,
        gridItems: List<GridOption>,
        footerItems: List<GridOption>,
        secondaryHero: GridOption? = null,
        onSelect: (String) -> Unit,
    ) {
        val dialog = newSheetDialog(context)
        val (shell, body) = sheetShell(context, title)

        // Primary hero card (full width)
        body.addView(
            buildHeroBannerCard(context, dialog, hero, onSelect),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                bottomMargin = UiKit.dp(context, 10)
            },
        )

        // Optional secondary full-width banner card (keeps remaining grid symmetrical)
        if (secondaryHero != null) {
            body.addView(
                buildHeroBannerCard(context, dialog, secondaryHero, onSelect),
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    bottomMargin = UiKit.dp(context, 10)
                },
            )
        }

        // 2-column compact Bento grid
        gridItems.chunked(2).forEach { pair ->
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            pair.forEachIndexed { idx, opt ->
                val tile = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    background = UiKit.roundedBg(context, UiKit.SURFACE_ALT, 14, UiKit.BORDER)
                    setPadding(
                        UiKit.dp(context, 12),
                        UiKit.dp(context, 11),
                        UiKit.dp(context, 12),
                        UiKit.dp(context, 11),
                    )
                    setOnClickListener {
                        dialog.dismiss()
                        onSelect(opt.id)
                    }
                }
                val topRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                topRow.addView(
                    tintedIconBox(context, opt.iconRes, opt.accentColor, 28, 15),
                    LinearLayout.LayoutParams(UiKit.dp(context, 28), UiKit.dp(context, 28)).apply {
                        marginEnd = UiKit.dp(context, 8)
                    },
                )
                topRow.addView(
                    TextView(context).apply {
                        text = opt.title
                        setTextColor(UiKit.TEXT)
                        textSize = 13f
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
                )
                tile.addView(topRow)
                if (opt.subtitle.isNotBlank()) {
                    tile.addView(
                        TextView(context).apply {
                            text = opt.subtitle
                            setTextColor(UiKit.MUTED)
                            textSize = 11f
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                            setPadding(0, UiKit.dp(context, 4), 0, 0)
                        },
                    )
                }
                row.addView(
                    tile,
                    LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                        if (idx == 0) marginEnd = UiKit.dp(context, 8)
                    },
                )
            }
            if (pair.size == 1) {
                row.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
            }
            body.addView(
                row,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    bottomMargin = UiKit.dp(context, 8)
                },
            )
        }

        // Compact footer vector pills
        if (footerItems.isNotEmpty()) {
            val footer = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, UiKit.dp(context, 4), 0, 0)
            }
            footerItems.forEachIndexed { idx, opt ->
                val pill = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    background = UiKit.roundedBg(context, UiKit.SURFACE_ALT, 999, UiKit.BORDER)
                    setPadding(UiKit.dp(context, 12), UiKit.dp(context, 9), UiKit.dp(context, 12), UiKit.dp(context, 9))
                    setOnClickListener {
                        dialog.dismiss()
                        onSelect(opt.id)
                    }
                }
                pill.addView(
                    ImageView(context).apply {
                        setImageResource(opt.iconRes)
                        imageTintList = android.content.res.ColorStateList.valueOf(UiKit.MUTED)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    },
                    LinearLayout.LayoutParams(UiKit.dp(context, 15), UiKit.dp(context, 15)).apply {
                        marginEnd = UiKit.dp(context, 6)
                    },
                )
                pill.addView(
                    TextView(context).apply {
                        text = opt.title
                        setTextColor(UiKit.MUTED)
                        textSize = 12f
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        maxLines = 1
                    },
                )
                footer.addView(
                    pill,
                    LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                        if (idx < footerItems.lastIndex) marginEnd = UiKit.dp(context, 8)
                    },
                )
            }
            body.addView(footer, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }

        showFullWidthSheet(dialog, shell)
    }
}
