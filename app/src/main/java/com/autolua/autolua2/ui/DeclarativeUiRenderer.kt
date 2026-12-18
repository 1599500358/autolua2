package com.autolua.autolua2.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.roundToInt

/**
 * Lightweight native Android declarative JSON config UI renderer (`ui.json` / `ui/ui.json`).
 * Supports pages/tabs, section, switch, input, number, slider, select, radio, checkbox_group,
 * text, and divider — two-way bound to `res/config.json` with named presets in `res/presets/`.
 */
object DeclarativeUiRenderer {
  private const val TAG = "DeclarativeUi"

  interface Handle {
    fun flush()
    fun destroy()
  }

  private data class OptionItem(val label: String, val value: String)

  private data class FieldBinding(
    val key: String,
    val defaultValue: Any?,
    val applyFromConfig: (JSONObject) -> Unit
  )

  private fun findActivity(ctx: Context): android.app.Activity? {
    var cur: Context? = ctx
    while (cur is android.content.ContextWrapper) {
      if (cur is android.app.Activity) return cur
      cur = cur.baseContext
    }
    return null
  }

  private fun showDialog(ctx: Context, builder: AlertDialog.Builder) {
    val dialog = builder.create()
    if (findActivity(ctx) == null) {
      dialog.window?.setType(
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
          android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
          @Suppress("DEPRECATION")
          android.view.WindowManager.LayoutParams.TYPE_PHONE
        }
      )
    }
    dialog.show()
  }

  fun mount(context: Context, container: ViewGroup, projectRootDir: String, schemaFile: File): Handle {
    val schema = JSONObject(schemaFile.readText(Charsets.UTF_8))
    val root = if (projectRootDir.endsWith('/') || projectRootDir.endsWith('\\')) projectRootDir else "$projectRootDir/"
    val configFile = File(root, "res/config.json")
    val presetsDir = File(root, "res/presets")
    val config = loadJsonObject(configFile)
    val handler = Handler(Looper.getMainLooper())
    val bindings = mutableListOf<FieldBinding>()
    var suppressEvents = false
    var dirty = false

    val saveNow = Runnable {
      if (!dirty) return@Runnable
      dirty = false
      writeJsonObject(configFile, config)
    }

    fun scheduleSave(immediate: Boolean = false) {
      dirty = true
      handler.removeCallbacks(saveNow)
      if (immediate) {
        saveNow.run()
      } else {
        handler.postDelayed(saveNow, 180L)
      }
    }

    val density = context.resources.displayMetrics.density
    fun dp(v: Int): Int = (v * density).roundToInt()
    fun dpF(v: Float): Float = v * density

    fun roundedBg(colorHex: String, radiusDp: Float = 8f, strokeHex: String? = null, strokeDp: Int = 1): GradientDrawable {
      return GradientDrawable().apply {
        setColor(Color.parseColor(colorHex))
        cornerRadius = dpF(radiusDp)
        if (strokeHex != null) {
          setStroke(dp(strokeDp), Color.parseColor(strokeHex))
        }
      }
    }

    val outer = LinearLayout(context).apply {
      orientation = LinearLayout.VERTICAL
      setBackgroundColor(Color.parseColor("#0F172A"))
      layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }

    // Optional description header
    val descText = schema.optString("description", "").trim()
    if (descText.isNotEmpty()) {
      outer.addView(TextView(context).apply {
        text = descText
        setTextColor(Color.parseColor("#94A3B8"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setPadding(dp(16), dp(10), dp(16), dp(6))
      })
    }

    fun applyAllBindings() {
      suppressEvents = true
      try {
        for (b in bindings) {
          b.applyFromConfig(config)
        }
      } finally {
        suppressEvents = false
      }
    }

    // Preset bar
    if (schema.optBoolean("presetsEnabled", true)) {
      val presetBar = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(Color.parseColor("#1E293B"))
        setPadding(dp(12), dp(8), dp(12), dp(8))
      }
      presetBar.addView(TextView(context).apply {
        text = "预设"
        setTextColor(Color.parseColor("#CBD5E1"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setPadding(0, 0, dp(8), 0)
      })
      val presetNames = mutableListOf<String>()
      val spinner = Spinner(context).apply {
        background = roundedBg("#0F172A", 6f, "#334155")
        setPadding(dp(8), dp(4), dp(8), dp(4))
        layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f)
      }
      val adapter = object : ArrayAdapter<String>(context, android.R.layout.simple_spinner_item, presetNames) {
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
          val v = super.getView(position, convertView, parent) as TextView
          v.setTextColor(Color.parseColor("#F1F5F9"))
          v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
          return v
        }
      }
      adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
      spinner.adapter = adapter

      var ignoreSpinnerOnce = false
      fun reloadPresets(selectName: String? = null) {
        ignoreSpinnerOnce = true
        presetNames.clear()
        presetNames.add("默认当前")
        if (presetsDir.isDirectory) {
          presetsDir.listFiles()
            ?.filter { it.isFile && it.extension.equals("json", ignoreCase = true) }
            ?.map { it.nameWithoutExtension }
            ?.sorted()
            ?.let { presetNames.addAll(it) }
        }
        adapter.notifyDataSetChanged()
        val idx = if (selectName != null) presetNames.indexOf(selectName).coerceAtLeast(0) else 0
        spinner.setSelection(idx, false)
        spinner.post { ignoreSpinnerOnce = false }
      }
      reloadPresets()

      spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
          if (ignoreSpinnerOnce || position <= 0) return
          val name = presetNames.getOrNull(position) ?: return
          val pf = File(presetsDir, "$name.json")
          if (!pf.isFile) return
          val loaded = loadJsonObject(pf)
          val keys = loaded.keys()
          while (keys.hasNext()) {
            val k = keys.next()
            config.put(k, loaded.get(k))
          }
          applyAllBindings()
          scheduleSave(immediate = true)
          Toast.makeText(context, "已加载预设：$name", Toast.LENGTH_SHORT).show()
        }

        override fun onNothingSelected(parent: AdapterView<*>?) {}
      }
      presetBar.addView(spinner)

      fun mkChipBtn(label: String, bg: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
          text = label
          setTextColor(Color.parseColor("#F8FAFC"))
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
          gravity = Gravity.CENTER
          background = roundedBg(bg, 6f)
          setPadding(dp(10), dp(6), dp(10), dp(6))
          layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)).apply {
            marginStart = dp(6)
          }
          setOnClickListener { onClick() }
        }
      }

      presetBar.addView(mkChipBtn("另存", "#2563EB") {
        val input = EditText(context).apply {
          hint = "输入预设名称（如：日常 / 省电）"
          setSingleLine(true)
          setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        showDialog(
          context,
          AlertDialog.Builder(context)
            .setTitle("保存当前配置为预设")
            .setView(input)
            .setPositiveButton("保存") { _, _ ->
              val raw = input.text?.toString()?.trim().orEmpty()
              val safe = raw.replace(Regex("[\\\\/:*?\"<>|]+"), "_").trim()
              if (safe.isEmpty()) return@setPositiveButton
              scheduleSave(immediate = true)
              writeJsonObject(File(presetsDir, "$safe.json"), config)
              reloadPresets(safe)
              Toast.makeText(context, "已保存预设：$safe", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
        )
      })

      presetBar.addView(mkChipBtn("删除", "#475569") {
        val pos = spinner.selectedItemPosition
        if (pos <= 0) {
          Toast.makeText(context, "请先选择要删除的预设", Toast.LENGTH_SHORT).show()
          return@mkChipBtn
        }
        val name = presetNames.getOrNull(pos) ?: return@mkChipBtn
        showDialog(
          context,
          AlertDialog.Builder(context)
            .setTitle("删除预设")
            .setMessage("确定要删除预设「$name」吗？")
            .setPositiveButton("删除") { _, _ ->
              File(presetsDir, "$name.json").delete()
              reloadPresets()
              Toast.makeText(context, "已删除预设：$name", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
        )
      })

      presetBar.addView(mkChipBtn("重置", "#334155") {
        showDialog(
          context,
          AlertDialog.Builder(context)
            .setTitle("重置默认配置")
            .setMessage("将当前表单中的所有字段恢复为默认值？")
            .setPositiveButton("重置") { _, _ ->
              for (b in bindings) {
                if (b.defaultValue != null) {
                  config.put(b.key, cloneJsonValue(b.defaultValue))
                }
              }
              applyAllBindings()
              scheduleSave(immediate = true)
              reloadPresets()
              Toast.makeText(context, "已恢复默认配置", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
        )
      })

      outer.addView(presetBar)
    }

    // Parse pages (either `pages: [{title, items}]` or flat `items: [...]`)
    val pages = mutableListOf<Pair<String, JSONArray>>()
    val pagesArr = schema.optJSONArray("pages")
    if (pagesArr != null && pagesArr.length() > 0) {
      for (i in 0 until pagesArr.length()) {
        val p = pagesArr.optJSONObject(i) ?: continue
        val title = p.optString("title", "页 ${i + 1}").ifBlank { "页 ${i + 1}" }
        val items = p.optJSONArray("items") ?: JSONArray()
        pages.add(title to items)
      }
    } else {
      pages.add(schema.optString("title", "配置") to (schema.optJSONArray("items") ?: JSONArray()))
    }

    fun parseOptions(arr: JSONArray?): List<OptionItem> {
      if (arr == null) return emptyList()
      val out = mutableListOf<OptionItem>()
      for (i in 0 until arr.length()) {
        val raw = arr.opt(i)
        when (raw) {
          is JSONObject -> {
            val v = raw.optString("value", raw.optString("label", ""))
            val l = raw.optString("label", v)
            out.add(OptionItem(l, v))
          }
          null -> {}
          else -> {
            val s = raw.toString()
            out.add(OptionItem(s, s))
          }
        }
      }
      return out
    }

    fun buildCard(): LinearLayout {
      return LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = roundedBg("#1E293B", 10f, "#334155")
        setPadding(dp(14), dp(10), dp(14), dp(10))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
          bottomMargin = dp(10)
        }
      }
    }

    fun addLabelBlock(parent: LinearLayout, label: String, desc: String) {
      if (label.isNotEmpty()) {
        parent.addView(TextView(context).apply {
          text = label
          setTextColor(Color.parseColor("#F1F5F9"))
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        })
      }
      if (desc.isNotEmpty()) {
        parent.addView(TextView(context).apply {
          text = desc
          setTextColor(Color.parseColor("#94A3B8"))
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
          setPadding(0, dp(2), 0, 0)
        })
      }
    }

    var seededDefaults = false
    fun seedDefault(key: String, def: Any?) {
      if (key.isEmpty() || def == null || config.has(key)) return
      config.put(key, cloneJsonValue(def))
      seededDefaults = true
    }

    fun buildItemsView(items: JSONArray): View {
      val scroll = ScrollView(context).apply {
        isFillViewport = true
        layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
      }
      val list = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(24))
      }
      for (i in 0 until items.length()) {
        val item = items.optJSONObject(i) ?: continue
        val type = item.optString("type", "").trim().lowercase()
        val key = item.optString("key", "").trim()
        val label = item.optString("label", "").trim()
        val desc = item.optString("desc", item.optString("description", "")).trim()
        val defVal = if (item.has("default") && !item.isNull("default")) item.get("default") else null

        when (type) {
          "section" -> {
            list.addView(TextView(context).apply {
              text = label.ifEmpty { item.optString("title", "") }
              setTextColor(Color.parseColor("#60A5FA"))
              setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
              typeface = Typeface.DEFAULT_BOLD
              setPadding(dp(2), dp(if (i == 0) 2 else 10), dp(2), dp(6))
            })
          }
          "divider" -> {
            list.addView(View(context).apply {
              setBackgroundColor(Color.parseColor("#334155"))
              layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(6)
                bottomMargin = dp(10)
              }
            })
          }
          "text", "label" -> {
            val tone = item.optString("tone", "muted")
            val color = when (tone) {
              "warn", "warning" -> "#FBBF24"
              "error", "danger" -> "#F87171"
              "info", "accent" -> "#38BDF8"
              "ok", "success" -> "#4ADE80"
              else -> "#94A3B8"
            }
            list.addView(TextView(context).apply {
              text = item.optString("text", label)
              setTextColor(Color.parseColor(color))
              setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
              setPadding(dp(4), dp(2), dp(4), dp(8))
            })
          }
          "switch", "boolean" -> {
            val defBool = (defVal as? Boolean) ?: false
            seedDefault(key, defBool)
            val card = buildCard()
            val row = LinearLayout(context).apply {
              orientation = LinearLayout.HORIZONTAL
              gravity = Gravity.CENTER_VERTICAL
            }
            val textCol = LinearLayout(context).apply {
              orientation = LinearLayout.VERTICAL
              layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(12)
              }
            }
            addLabelBlock(textCol, label.ifEmpty { key }, desc)
            val sw = SwitchCompat(context).apply {
              isChecked = config.optBoolean(key, defBool)
              setOnCheckedChangeListener { _, checked ->
                if (suppressEvents || key.isEmpty()) return@setOnCheckedChangeListener
                config.put(key, checked)
                scheduleSave(immediate = true)
              }
            }
            row.addView(textCol)
            row.addView(sw)
            card.addView(row)
            list.addView(card)
            if (key.isNotEmpty()) {
              bindings.add(FieldBinding(key, defBool) { cfg ->
                sw.isChecked = cfg.optBoolean(key, defBool)
              })
            }
          }
          "input", "text_input", "number" -> {
            val isNum = type == "number"
            val defObj: Any = if (isNum) {
              (defVal as? Number)?.toDouble() ?: 0.0
            } else {
              defVal?.toString() ?: ""
            }
            seedDefault(key, if (isNum && (defObj as Double) == Math.rint(defObj)) defObj.toLong() else defObj)
            val card = buildCard()
            addLabelBlock(card, label.ifEmpty { key }, desc)
            val edit = EditText(context).apply {
              hint = item.optString("placeholder", "")
              setHintTextColor(Color.parseColor("#64748B"))
              setTextColor(Color.parseColor("#F8FAFC"))
              setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
              background = roundedBg("#0F172A", 6f, "#475569")
              setPadding(dp(10), dp(8), dp(10), dp(8))
              layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
              }
              if (isNum) {
                val step = item.optDouble("step", 1.0)
                inputType = if (step == Math.rint(step)) {
                  InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
                } else {
                  InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED or InputType.TYPE_NUMBER_FLAG_DECIMAL
                }
              } else {
                isSingleLine = !item.optBoolean("multiline", false)
              }
              setText(if (config.has(key)) config.opt(key)?.toString().orEmpty() else "")
              addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                  if (suppressEvents || key.isEmpty()) return
                  val txt = s?.toString().orEmpty()
                  if (isNum) {
                    val parsed = txt.toDoubleOrNull() ?: return
                    val minV = if (item.has("min")) item.optDouble("min", -Double.MAX_VALUE) else -Double.MAX_VALUE
                    val maxV = if (item.has("max")) item.optDouble("max", Double.MAX_VALUE) else Double.MAX_VALUE
                    val clamped = parsed.coerceIn(minV, maxV)
                    if (clamped == Math.rint(clamped)) config.put(key, clamped.toLong()) else config.put(key, clamped)
                  } else {
                    config.put(key, txt)
                  }
                  scheduleSave(immediate = false)
                }
              })
            }
            card.addView(edit)
            list.addView(card)
            if (key.isNotEmpty()) {
              bindings.add(FieldBinding(key, defObj) { cfg ->
                val target = if (cfg.has(key)) cfg.opt(key)?.toString().orEmpty() else ""
                if (edit.text?.toString() != target) {
                  edit.setText(target)
                }
              })
            }
          }
          "slider", "seekbar" -> {
            val minV = item.optDouble("min", 0.0)
            val maxV = item.optDouble("max", 100.0).coerceAtLeast(minV + 1e-6)
            val step = item.optDouble("step", 1.0).coerceAtLeast(0.01)
            val unit = item.optString("unit", "")
            val defNum = ((defVal as? Number)?.toDouble() ?: minV).coerceIn(minV, maxV)
            val isInt = step == Math.rint(step) && minV == Math.rint(minV)
            seedDefault(key, if (isInt) defNum.roundToInt() else defNum)
            val steps = ((maxV - minV) / step).roundToInt().coerceAtLeast(1)

            fun formatVal(v: Double): String {
              val numStr = if (isInt) v.roundToInt().toString() else String.format(java.util.Locale.US, "%.2f", v).trimEnd('0').trimEnd('.')
              return if (unit.isNotEmpty()) "$numStr $unit" else numStr
            }

            val card = buildCard()
            val hdr = LinearLayout(context).apply {
              orientation = LinearLayout.HORIZONTAL
              gravity = Gravity.CENTER_VERTICAL
            }
            val lblCol = LinearLayout(context).apply {
              orientation = LinearLayout.VERTICAL
              layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            addLabelBlock(lblCol, label.ifEmpty { key }, desc)
            val valTv = TextView(context).apply {
              setTextColor(Color.parseColor("#38BDF8"))
              setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
              typeface = Typeface.DEFAULT_BOLD
            }
            hdr.addView(lblCol)
            hdr.addView(valTv)
            card.addView(hdr)

            val initVal = config.optDouble(key, defNum).coerceIn(minV, maxV)
            valTv.text = formatVal(initVal)
            val seek = SeekBar(context).apply {
              max = steps
              progress = ((initVal - minV) / step).roundToInt().coerceIn(0, steps)
              layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
              }
              setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                  val v = (minV + progress * step).coerceIn(minV, maxV)
                  valTv.text = formatVal(v)
                  if (suppressEvents || !fromUser || key.isEmpty()) return
                  if (isInt) config.put(key, v.roundToInt()) else config.put(key, v)
                  scheduleSave(immediate = false)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                  if (!suppressEvents) scheduleSave(immediate = true)
                }
              })
            }
            card.addView(seek)
            list.addView(card)
            if (key.isNotEmpty()) {
              bindings.add(FieldBinding(key, if (isInt) defNum.roundToInt() else defNum) { cfg ->
                val v = cfg.optDouble(key, defNum).coerceIn(minV, maxV)
                seek.progress = ((v - minV) / step).roundToInt().coerceIn(0, steps)
                valTv.text = formatVal(v)
              })
            }
          }
          "select", "dropdown" -> {
            val opts = parseOptions(item.optJSONArray("options"))
            val defStr = defVal?.toString() ?: opts.firstOrNull()?.value.orEmpty()
            seedDefault(key, defStr)
            val card = buildCard()
            addLabelBlock(card, label.ifEmpty { key }, desc)
            val labels = opts.map { it.label }
            val spinner = Spinner(context).apply {
              background = roundedBg("#0F172A", 6f, "#475569")
              setPadding(dp(8), dp(6), dp(8), dp(6))
              layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)).apply {
                topMargin = dp(8)
              }
            }
            val adapter = object : ArrayAdapter<String>(context, android.R.layout.simple_spinner_item, labels) {
              override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent) as TextView
                v.setTextColor(Color.parseColor("#F8FAFC"))
                v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                return v
              }
            }
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            spinner.adapter = adapter
            val cur = config.optString(key, defStr)
            val initIdx = opts.indexOfFirst { it.value == cur }.coerceAtLeast(0)
            if (opts.isNotEmpty()) spinner.setSelection(initIdx, false)
            spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
              override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressEvents || key.isEmpty()) return
                val chosen = opts.getOrNull(position)?.value ?: return
                config.put(key, chosen)
                scheduleSave(immediate = true)
              }
              override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
            card.addView(spinner)
            list.addView(card)
            if (key.isNotEmpty()) {
              bindings.add(FieldBinding(key, defStr) { cfg ->
                val v = cfg.optString(key, defStr)
                val idx = opts.indexOfFirst { it.value == v }
                if (idx >= 0) spinner.setSelection(idx, false)
              })
            }
          }
          "radio" -> {
            val opts = parseOptions(item.optJSONArray("options"))
            val defStr = defVal?.toString() ?: opts.firstOrNull()?.value.orEmpty()
            seedDefault(key, defStr)
            val card = buildCard()
            addLabelBlock(card, label.ifEmpty { key }, desc)
            val rg = RadioGroup(context).apply {
              orientation = if (item.optBoolean("horizontal", opts.size <= 3)) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
              layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
              }
            }
            val cur = config.optString(key, defStr)
            val buttons = mutableListOf<Pair<RadioButton, String>>()
            for (opt in opts) {
              val rb = RadioButton(context).apply {
                id = View.generateViewId()
                text = opt.label
                setTextColor(Color.parseColor("#E2E8F0"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setPadding(dp(4), dp(4), dp(14), dp(4))
                isChecked = opt.value == cur
              }
              rg.addView(rb)
              buttons.add(rb to opt.value)
            }
            rg.setOnCheckedChangeListener { _, checkedId ->
              if (suppressEvents || key.isEmpty()) return@setOnCheckedChangeListener
              val match = buttons.firstOrNull { it.first.id == checkedId } ?: return@setOnCheckedChangeListener
              config.put(key, match.second)
              scheduleSave(immediate = true)
            }
            card.addView(rg)
            list.addView(card)
            if (key.isNotEmpty()) {
              bindings.add(FieldBinding(key, defStr) { cfg ->
                val v = cfg.optString(key, defStr)
                for ((rb, ov) in buttons) rb.isChecked = (ov == v)
              })
            }
          }
          "checkbox_group" -> {
            val opts = parseOptions(item.optJSONArray("options"))
            val defArr = (defVal as? JSONArray) ?: JSONArray()
            seedDefault(key, defArr)
            val card = buildCard()
            addLabelBlock(card, label.ifEmpty { key }, desc)
            val curSet = jsonArrayToSet(config.optJSONArray(key) ?: defArr)
            val boxes = mutableListOf<Pair<CheckBox, String>>()
            val boxWrap = LinearLayout(context).apply {
              orientation = LinearLayout.VERTICAL
              setPadding(0, dp(6), 0, 0)
            }
            for (opt in opts) {
              val cb = CheckBox(context).apply {
                text = opt.label
                setTextColor(Color.parseColor("#E2E8F0"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                isChecked = curSet.contains(opt.value)
                setOnCheckedChangeListener { _, _ ->
                  if (suppressEvents || key.isEmpty()) return@setOnCheckedChangeListener
                  val out = JSONArray()
                  for ((b, v) in boxes) {
                    if (b.isChecked) out.put(v)
                  }
                  config.put(key, out)
                  scheduleSave(immediate = true)
                }
              }
              boxWrap.addView(cb)
              boxes.add(cb to opt.value)
            }
            card.addView(boxWrap)
            list.addView(card)
            if (key.isNotEmpty()) {
              bindings.add(FieldBinding(key, defArr) { cfg ->
                val set = jsonArrayToSet(cfg.optJSONArray(key) ?: defArr)
                for ((b, v) in boxes) b.isChecked = set.contains(v)
              })
            }
          }
          else -> {
            Log.w(TAG, "Ignoring unknown ui.json item type: $type")
          }
        }
      }
      scroll.addView(list)
      return scroll
    }

    val pageViews = pages.map { buildItemsView(it.second) }

    if (pages.size > 1) {
      val tabScroll = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        setBackgroundColor(Color.parseColor("#162032"))
      }
      val tabRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(dp(10), dp(6), dp(10), dp(6))
      }
      val tabViews = mutableListOf<TextView>()
      fun selectTab(idx: Int) {
        for (i in tabViews.indices) {
          val active = i == idx
          tabViews[i].background = if (active) roundedBg("#2563EB", 14f) else roundedBg("#1E293B", 14f, "#334155")
          tabViews[i].setTextColor(Color.parseColor(if (active) "#FFFFFF" else "#CBD5E1"))
          pageViews[i].visibility = if (active) View.VISIBLE else View.GONE
        }
      }
      for (i in pages.indices) {
        val tv = TextView(context).apply {
          text = pages[i].first
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
          setPadding(dp(14), dp(6), dp(14), dp(6))
          layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(8)
          }
          setOnClickListener { selectTab(i) }
        }
        tabRow.addView(tv)
        tabViews.add(tv)
      }
      tabScroll.addView(tabRow)
      outer.addView(tabScroll)
      val host = FrameLayout(context).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
      }
      for (pv in pageViews) host.addView(pv)
      outer.addView(host)
      selectTab(0)
    } else if (pageViews.isNotEmpty()) {
      val host = FrameLayout(context).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
      }
      host.addView(pageViews[0])
      outer.addView(host)
    }

    if (seededDefaults) {
      writeJsonObject(configFile, config)
    }

    container.removeAllViews()
    container.addView(outer)

    return object : Handle {
      override fun flush() {
        handler.removeCallbacks(saveNow)
        if (dirty) {
          dirty = false
          writeJsonObject(configFile, config)
        }
      }

      override fun destroy() {
        flush()
      }
    }
  }

  private fun loadJsonObject(file: File): JSONObject {
    if (!file.isFile) return JSONObject()
    return try {
      JSONObject(file.readText(Charsets.UTF_8))
    } catch (_: Throwable) {
      JSONObject()
    }
  }

  private fun writeJsonObject(file: File, obj: JSONObject) {
    try {
      com.autolua.autolua2.base.ProjectUiHelper.writeBytesReplacing(
        file,
        obj.toString(2).toByteArray(Charsets.UTF_8)
      )
    } catch (t: Throwable) {
      Log.w(TAG, "Failed to write ${file.absolutePath}: ${t.message}")
    }
  }

  private fun jsonArrayToSet(arr: JSONArray): Set<String> {
    val set = LinkedHashSet<String>()
    for (i in 0 until arr.length()) {
      set.add(arr.opt(i)?.toString().orEmpty())
    }
    return set
  }

  private fun cloneJsonValue(value: Any): Any {
    return when (value) {
      is JSONArray -> JSONArray(value.toString())
      is JSONObject -> JSONObject(value.toString())
      else -> value
    }
  }
}
