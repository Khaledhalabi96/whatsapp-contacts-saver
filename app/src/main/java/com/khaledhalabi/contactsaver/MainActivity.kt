package com.khaledhalabi.contactsaver

import android.Manifest
import android.accounts.AccountManager
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentProviderOperation
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.provider.ContactsContract
import android.provider.OpenableColumns
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.OutputStreamWriter
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {
    private enum class Page { SOURCE, INPUT, PROCESSING, RESULTS }

    private data class ExtractionMode(
        val type: DatabaseExtractor.Mode,
        val title: String,
        val subtitle: String,
        val icon: String
    )

    private val modes = listOf(
        ExtractionMode(DatabaseExtractor.Mode.ALL, "استخراج شامل", "جميع الأرقام من المحادثات وأعضاء المجموعات", "✦"),
        ExtractionMode(DatabaseExtractor.Mode.CHATS, "المحادثات فقط", "أرقام المحادثات الفردية فقط", "◉"),
        ExtractionMode(DatabaseExtractor.Mode.GROUPS, "المجموعات والمجتمعات", "اختيار مجموعة أو مجتمع واحد أو عدة عناصر", "◎"),
        ExtractionMode(DatabaseExtractor.Mode.LABELS, "التصنيفات", "استخراج الأرقام حسب تصنيفات واتساب المتاحة", "▤")
    )

    private val background: ExecutorService = Executors.newSingleThreadExecutor()
    private var page = Page.SOURCE
    private var selectedMode = modes.first()
    private var backupUri: Uri? = null
    private var keyFileUri: Uri? = null
    private var accountEmail: String? = null
    private var backupName = ""
    private var keyFileName = ""
    private var processingCancelled = AtomicBoolean(false)
    private var processingThread: Thread? = null
    private var decryptedFile: java.io.File? = null
    private var groupNumbers: Map<String, Set<String>> = emptyMap()
    private var labelNumbers: Map<String, Set<String>> = emptyMap()
    private var visibleNumbers = emptySet<String>()
    private var searchQuery = ""
    private var keyValue = ""
    private var pendingExport: String? = null
    private var keyInput: EditText? = null
    private var keyStatus: TextView? = null
    private var continueButton: Button? = null
    private var processingProgress: ProgressBar? = null
    private var processingPercent: TextView? = null
    private var stepViews = emptyList<TextView>()
    private var resultList: ListView? = null
    private var resultCount: TextView? = null
    private var searchInput: EditText? = null
    private var savingRequested = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = BLACK
        window.navigationBarColor = BLACK
        window.decorView.systemUiVisibility = 0
        cleanupTemporaryFiles()
        showSourcePage()
    }

    override fun onDestroy() {
        if (page == Page.PROCESSING) {
            processingCancelled.set(true)
            processingThread?.interrupt()
        }
        background.shutdownNow()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Android")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        when (requestCode) {
            PICK_BACKUP -> {
                backupUri = data.data ?: return
                takeReadPermission(data, backupUri!!)
                backupName = displayName(backupUri!!) ?: "ملف النسخة الاحتياطية"
                refreshInputPage()
            }
            PICK_CRYPT14_KEY -> {
                keyFileUri = data.data ?: return
                takeReadPermission(data, keyFileUri!!)
                keyFileName = displayName(keyFileUri!!) ?: "ملف مفتاح crypt14"
                refreshInputPage()
            }
            PICK_ACCOUNT -> {
                accountEmail = data.getStringExtra(AccountManager.KEY_ACCOUNT_NAME)
                refreshInputPage()
            }
            EXPORT_FILE -> writeExport(data.data ?: return, pendingExport ?: return)
        }
    }

    override fun onBackPressed() {
        when (page) {
            Page.SOURCE -> super.onBackPressed()
            Page.INPUT -> showSourcePage()
            Page.PROCESSING -> cancelProcessing()
            Page.RESULTS -> {
                page = Page.INPUT
                showInputPage()
            }
        }
    }

    private fun showSourcePage() {
        page = Page.SOURCE
        val root = pageRoot()
        addHeader(root, "Halabi Numbers", "استخراج جهات الاتصال محلياً من نسخة WhatsApp الاحتياطية")
        addTitle(root, "اختر نوع الاستخراج", "حدد المصدر الذي تريد استخراج جهات الاتصال منه")

        val grid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        for (row in 0..1) {
            val rowView = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (column in 0..1) {
                val mode = modes[row * 2 + column]
                val card = sourceCard(mode)
                val params = LinearLayout.LayoutParams(0, dp(174), 1f)
                params.setMargins(dp(5), dp(6), dp(5), dp(6))
                rowView.addView(card, params)
            }
            grid.addView(rowView, matchWrap())
        }
        root.addView(grid, matchWrap())
        addInfoCard(root, "خصوصيتك أولاً - تتم معالجة النسخة والبيانات محلياً على جهازك.")
        addInfoCard(root, "لا يمكن للتطبيق قراءة بيانات WhatsApp مباشرة؛ اختر نسخة احتياطية ومفتاحها بنفسك.")
        setContentView(scrollPage(root))
    }

    private fun sourceCard(mode: ExtractionMode): View {
        val selected = selectedMode.type == mode.type
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = rounded(if (selected) DARK_SELECTED else CARD, GREEN, if (selected) 3 else 1)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                selectedMode = mode
                showInputPage()
            }
        }
        val icon = TextView(this).apply {
            text = if (selected) "✓" else mode.icon
            textSize = 23f
            setTextColor(if (selected) BLACK else GREEN)
            gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            if (selected) {
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(BRIGHT_GREEN)
                }
            }
        }
        val title = TextView(this).apply {
            text = mode.title
            textSize = 15f
            setTextColor(WHITE)
            gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding(0, dp(7), 0, dp(5))
        }
        val subtitle = TextView(this).apply {
            text = mode.subtitle
            textSize = 12f
            setTextColor(LIGHT_GREY)
            gravity = Gravity.CENTER
        }
        card.addView(icon, LinearLayout.LayoutParams(dp(38), dp(38)))
        card.addView(title, matchWrap())
        card.addView(subtitle, matchWrap())
        return card
    }

    private fun showInputPage() {
        page = Page.INPUT
        val root = pageRoot()
        addHeader(root, "Halabi Numbers", "النوع المحدد: ${selectedMode.title}", back = true)
        addTitle(root, "اختر ملف النسخة الاحتياطية", "اختر نسخة WhatsApp محلية من جهازك")

        val backupCard = card()
        backupCard.addView(label("ملف النسخة الاحتياطية", 18, WHITE, bold = true), matchWrap())
        backupCard.addView(label("يدعم ملفات crypt14 و crypt15", 14, LIGHT_GREY), topMargin(6))
        backupCard.addView(actionButton("اختيار ملف النسخة الاحتياطية") {
            launchDocumentPicker(PICK_BACKUP, "application/octet-stream")
        }, topMargin(14))
        backupName.takeIf(String::isNotBlank)?.let {
            backupCard.addView(label(it, 13, GREEN), topMargin(8))
        }
        root.addView(backupCard, topMargin(8))

        val keyCard = card()
        keyCard.addView(label("مفتاح النسخة الاحتياطية", 18, WHITE, bold = true), matchWrap())
        keyCard.addView(label("أدخل المفتاح المكوّن من 64 رمزاً (لملفات crypt15)", 14, LIGHT_GREY), topMargin(5))
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val field = EditText(this).apply {
            hint = "64 رمزاً سداسيّاً عشرياً"
            setHintTextColor(MUTED)
            setTextColor(WHITE)
            textSize = 16f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            backgroundTintList = ColorStateList.valueOf(GREEN)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setText(keyValue)
        }
        keyInput = field
        val toggle = ImageButton(this).apply {
            contentDescription = "إظهار أو إخفاء المفتاح"
            setImageResource(android.R.drawable.ic_menu_view)
            imageTintList = ColorStateList.valueOf(GREEN)
            backgroundTintList = ColorStateList.valueOf(BLACK)
            setOnClickListener {
                val shown = field.inputType and InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD != 0
                field.inputType = if (shown) {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                } else {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                }
                field.setSelection(field.text?.length ?: 0)
            }
        }
        inputRow.addView(field, LinearLayout.LayoutParams(0, dp(52), 1f))
        inputRow.addView(toggle, LinearLayout.LayoutParams(dp(48), dp(48)))
        keyCard.addView(inputRow, topMargin(8))
        val keyActions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        keyActions.addView(secondaryButton("لصق المفتاح") {
            val clip = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            field.setText(clip.primaryClip?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString().orEmpty())
        }, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(6) })
        keyActions.addView(secondaryButton("مسح") { field.text?.clear() }, LinearLayout.LayoutParams(0, dp(46), 1f))
        keyCard.addView(keyActions, topMargin(8))
        keyStatus = label("أدخل مفتاحاً صالحاً للمتابعة", 13, LIGHT_GREY)
        keyCard.addView(keyStatus, topMargin(7))
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                keyValue = s?.toString().orEmpty()
                updateKeyState(keyValue)
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        root.addView(keyCard, topMargin(10))

        val oldKeyCard = card()
        oldKeyCard.addView(label("ملف مفتاح crypt14", 17, WHITE, bold = true), matchWrap())
        oldKeyCard.addView(label("crypt14 يحتاج ملف المفتاح الأصلي من WhatsApp (158 بايتاً)، ولا يُفك بالمفتاح ذي 64 رمزاً.", 13, LIGHT_GREY), topMargin(5))
        oldKeyCard.addView(actionButton("اختيار ملف مفتاح crypt14") {
            launchDocumentPicker(PICK_CRYPT14_KEY, "*/*")
        }, topMargin(10))
        keyFileName.takeIf(String::isNotBlank)?.let {
            oldKeyCard.addView(label("✓ $it", 13, GREEN), topMargin(6))
        }
        root.addView(oldKeyCard, topMargin(10))

        val accountCard = card()
        accountCard.addView(label("حساب Gmail", 18, WHITE, bold = true), matchWrap())
        accountCard.addView(actionButton("اختيار حساب Gmail") { chooseGoogleAccount() }, topMargin(10))
        accountEmail?.let { accountCard.addView(label(it, 14, GREEN), topMargin(7)) }
        root.addView(accountCard, topMargin(10))

        addInfoCard(root, "لا يتم رفع النسخة أو المفتاح إلى أي خادم.")
        val continueView = actionButton("متابعة") { beginProcessing() }
        continueButton = continueView
        continueView.isEnabled = backupUri != null &&
            (isValidKey(field.text?.toString().orEmpty()) || keyFileUri != null)
        root.addView(continueView, topMargin(18))
        setContentView(scrollPage(root))
        updateKeyState(field.text?.toString().orEmpty())
    }

    private fun refreshInputPage() {
        if (page == Page.INPUT) showInputPage()
    }

    private fun updateKeyState(value: String) {
        val valid = isValidKey(value)
        keyStatus?.text = when {
            valid -> "✓ المفتاح جاهز"
            keyFileUri != null -> "✓ ملف مفتاح crypt14 جاهز"
            value.isNotEmpty() -> "المفتاح يجب أن يتكون من 64 رمزاً سداسيّاً عشرياً"
            else -> "أدخل مفتاحاً صالحاً للمتابعة"
        }
        keyStatus?.setTextColor(if (valid || keyFileUri != null) GREEN else LIGHT_GREY)
        continueButton?.isEnabled = backupUri != null && (valid || keyFileUri != null)
    }

    private fun isValidKey(value: String) = value.matches(Regex("[0-9a-fA-F]{64}"))

    private fun chooseGoogleAccount() {
        try {
            val intent = AccountManager.newChooseAccountIntent(
                null,
                null,
                arrayOf("com.google"),
                false,
                "اختر حساب Google لحفظ جهات الاتصال فيه",
                null,
                null,
                null
            )
            startActivityForResult(intent, PICK_ACCOUNT)
        } catch (_: Exception) {
            toast("تعذر فتح قائمة حسابات Google على هذا الجهاز.")
        }
    }

    private fun beginProcessing() {
        val uri = backupUri ?: return
        val key = keyInput?.text?.toString().orEmpty()
        if (!isValidKey(key) && keyFileUri == null) {
            toast("أدخل مفتاح crypt15 ذي 64 رمزاً أو اختر ملف مفتاح crypt14.")
            return
        }
        processingCancelled = AtomicBoolean(false)
        page = Page.PROCESSING
        showProcessingPage()
        background.execute {
            var plain: java.io.File? = null
            processingThread = Thread.currentThread()
            try {
                runOnUiThread { setStep(0, "جاري التنفيذ") }
                val decrypted = BackupCrypto.decrypt(
                    this,
                    uri,
                    keyFileUri,
                    key,
                    { processingCancelled.get() || Thread.currentThread().isInterrupted }
                ) { progress ->
                    runOnUiThread { updateProgress(progress) }
                }
                plain = decrypted.file
                decryptedFile = plain
                runOnUiThread {
                    setStep(0, "اكتمل")
                    setStep(1, "اكتمل")
                    setStep(2, "جاري التنفيذ")
                    updateProgress(48)
                }
                val result = DatabaseExtractor.extract(
                    plain,
                    selectedMode.type,
                    { processingCancelled.get() || Thread.currentThread().isInterrupted }
                ) { progress ->
                    runOnUiThread { updateProgress(progress) }
                }
                if (processingCancelled.get()) error("تم إلغاء العملية.")
                runOnUiThread {
                    setStep(2, "اكتمل")
                    setStep(3, "اكتمل")
                    updateProgress(100)
                    onExtractionComplete(result)
                }
            } catch (failure: Exception) {
                runOnUiThread {
                    if (processingCancelled.get() || failure.message == "تم إلغاء العملية.") {
                        showInputPage()
                        toast("تم إلغاء العملية.")
                    } else {
                        showInputPage()
                        toast(failure.message ?: "تعذرت معالجة النسخة.")
                    }
                }
            } finally {
                plain?.delete()
                decryptedFile = null
                processingThread = null
            }
        }
    }

    private fun showProcessingPage() {
        val root = pageRoot()
        addHeader(root, "Halabi Numbers", "معالجة محلية وآمنة")
        addTitle(root, "جاري المعالجة", "يرجى إبقاء التطبيق مفتوحاً حتى اكتمال العملية")
        val progressCard = card()
        val percentRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        percentRow.addView(label("التقدم", 16, WHITE, bold = true), LinearLayout.LayoutParams(0, dp(32), 1f))
        processingPercent = label("0%", 18, GREEN, bold = true)
        percentRow.addView(processingPercent)
        progressCard.addView(percentRow, matchWrap())
        processingProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = ColorStateList.valueOf(GREEN)
            progressBackgroundTintList = ColorStateList.valueOf(DARK_GREY)
        }
        progressCard.addView(processingProgress, topMargin(12))
        root.addView(progressCard, topMargin(8))

        val steps = listOf("قراءة الملف", "فك التشفير", "تجهيز قاعدة البيانات", "استخراج الأرقام", "إنشاء ملفات التصدير")
        stepViews = steps.map { text ->
            val step = label("○  $text", 16, LIGHT_GREY)
            step.setPadding(dp(8), dp(12), dp(8), dp(12))
            root.addView(step, matchWrap())
            step
        }
        root.addView(secondaryButton("إلغاء العملية") { cancelProcessing() }, topMargin(18))
        setContentView(scrollPage(root))
    }

    private fun setStep(index: Int, state: String) {
        if (index !in stepViews.indices) return
        val prefix = when (state) {
            "اكتمل" -> "✓"
            "جاري التنفيذ" -> "◌"
            else -> "○"
        }
        stepViews[index].text = "$prefix  ${listOf("قراءة الملف", "فك التشفير", "تجهيز قاعدة البيانات", "استخراج الأرقام", "إنشاء ملفات التصدير")[index]}"
        stepViews[index].setTextColor(if (state == "اكتمل" || state == "جاري التنفيذ") GREEN else LIGHT_GREY)
    }

    private fun updateProgress(value: Int) {
        processingProgress?.progress = value.coerceIn(0, 100)
        processingPercent?.text = "${value.coerceIn(0, 100)}%"
        when {
            value < 10 -> setStep(0, "جاري التنفيذ")
            value < 45 -> {
                setStep(0, "اكتمل")
                setStep(1, "جاري التنفيذ")
            }
            value < 60 -> {
                setStep(0, "اكتمل")
                setStep(1, "اكتمل")
                setStep(2, "جاري التنفيذ")
            }
            value < 100 -> {
                setStep(0, "اكتمل")
                setStep(1, "اكتمل")
                setStep(2, "اكتمل")
                setStep(3, "جاري التنفيذ")
            }
        }
    }

    private fun cancelProcessing() {
        processingCancelled.set(true)
        processingThread?.interrupt()
    }

    private fun onExtractionComplete(result: DatabaseExtractor.Result) {
        groupNumbers = result.groups
        labelNumbers = result.labels
        visibleNumbers = result.numbers
        searchQuery = ""
        if (selectedMode.type == DatabaseExtractor.Mode.GROUPS && result.groups.isNotEmpty()) {
            chooseBuckets(result.groups, "اختر المجموعات")
        } else if (selectedMode.type == DatabaseExtractor.Mode.LABELS && result.labels.isNotEmpty()) {
            chooseBuckets(result.labels, "اختر التصنيفات")
        } else {
            showResultsPage()
            if (selectedMode.type == DatabaseExtractor.Mode.LABELS && result.labels.isEmpty()) {
                toast("لم يتم العثور على تصنيفات WhatsApp في قاعدة البيانات.")
            }
        }
    }

    private fun chooseBuckets(buckets: Map<String, Set<String>>, title: String) {
        val names = buckets.keys.toList()
        val checked = BooleanArray(names.size) { true }
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(title)
            .setMultiChoiceItems(names.toTypedArray(), checked) { _, which, selected ->
                checked[which] = selected
            }
            .setNegativeButton("إلغاء") { _, _ -> showResultsPage() }
            .setPositiveButton("استخراج المحدد") { _, _ ->
                visibleNumbers = names.indices.filter { checked[it] }
                    .flatMap { buckets[names[it]].orEmpty() }
                    .toSet()
                showResultsPage()
            }
            .setCancelable(false)
            .show()
    }

    private fun showResultsPage() {
        page = Page.RESULTS
        val root = pageRoot()
        addHeader(root, "Halabi Numbers", "نتائج استخراج ${selectedMode.title}", back = true)
        resultCount = label("إجمالي الأرقام: ${visibleNumbers.size}", 20, GREEN, bold = true)
        root.addView(resultCount, topMargin(8))

        searchInput = EditText(this).apply {
            hint = "بحث في الأرقام"
            setHintTextColor(MUTED)
            setTextColor(WHITE)
            textSize = 15f
            inputType = InputType.TYPE_CLASS_TEXT
            background = rounded(CARD, GREEN, 1)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    searchQuery = s?.toString().orEmpty()
                    renderNumberList()
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        root.addView(searchInput, topMargin(10))

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        actions.addView(actionButton("حفظ على Gmail") { requestGmailSave() }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(5) })
        actions.addView(secondaryButton("تصدير VCF") { startExport("vcf") }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(5) })
        root.addView(actions, topMargin(10))
        val moreActions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        moreActions.addView(secondaryButton("تصدير CSV") { startExport("csv") }, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(5) })
        moreActions.addView(secondaryButton("نسخ الكل") { copyAll() }, LinearLayout.LayoutParams(0, dp(46), 1f))
        root.addView(moreActions, topMargin(6))

        val buckets = when (selectedMode.type) {
            DatabaseExtractor.Mode.GROUPS -> groupNumbers
            DatabaseExtractor.Mode.LABELS -> labelNumbers
            else -> emptyMap()
        }
        if (buckets.isNotEmpty()) {
            root.addView(secondaryButton("تغيير الاختيار") {
                chooseBuckets(buckets, if (selectedMode.type == DatabaseExtractor.Mode.GROUPS) "اختر المجموعات" else "اختر التصنيفات")
            }, topMargin(8))
        }
        val numberList = ListView(this).apply {
            divider = rounded(DARK_GREY, DARK_GREY, 1)
            dividerHeight = dp(5)
            setBackgroundColor(BLACK)
        }
        resultList = numberList
        root.addView(numberList, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
            topMargin = dp(8)
        })
        applySystemInsets(root)
        setContentView(root)
        renderNumberList()
    }

    private fun renderNumberList() {
        val list = resultList ?: return
        val query = searchQuery.trim()
        val filtered = visibleNumbers.filter { query.isEmpty() || it.contains(query, true) }.sorted()
        resultCount?.text = "إجمالي الأرقام: ${visibleNumbers.size}  •  المعروض: ${filtered.size}"
        val rows = if (filtered.isEmpty()) listOf("لا توجد أرقام مطابقة.") else filtered
        list.adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, rows) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = (convertView as? TextView) ?: TextView(this@MainActivity)
                row.text = getItem(position)
                row.textSize = 16f
                row.setTextColor(if (filtered.isEmpty()) LIGHT_GREY else WHITE)
                row.setPadding(dp(14), dp(12), dp(14), dp(12))
                row.background = rounded(CARD, DARK_GREY, 1)
                row.layoutDirection = View.LAYOUT_DIRECTION_LTR
                return row
            }
        }
    }

    private fun requestGmailSave() {
        if (accountEmail.isNullOrBlank()) {
            AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setMessage("اختر حساب Gmail أولاً لحفظ جهات الاتصال فيه.")
                .setPositiveButton("اختيار حساب") { _, _ -> chooseGoogleAccount() }
                .setNegativeButton("إلغاء", null)
                .show()
            return
        }
        if (!hasContactsPermission()) {
            savingRequested = true
            requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS), SAVE_PERMISSION)
            return
        }
        finishGmailSave()
    }

    private fun finishGmailSave() {
        savingRequested = false
        if (!hasContactsPermission()) {
            toast("يلزم السماح بإضافة جهات الاتصال.")
            return
        }
        val email = accountEmail ?: run {
            toast("اختر حساب Gmail أولاً.")
            return
        }
        val selected = visibleNumbers.sorted()
        Thread {
            try {
                val already = existingGoogleNumbers(email)
                val newNumbers = selected.filterNot { normalizePhone(it) in already }
                var saved = 0
                newNumbers.chunked(30).forEach { batch ->
                    val operations = ArrayList<ContentProviderOperation>(batch.size * 3)
                    batch.forEachIndexed { index, number ->
                        val rawIndex = index * 3
                        operations.add(ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                            .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, "com.google")
                            .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, email)
                            .build())
                        operations.add(ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                            .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawIndex)
                            .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                            .withValue(ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME, "Car-${saved + index + 1}")
                            .build())
                        operations.add(ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                            .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, rawIndex)
                            .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE)
                            .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, number)
                            .withValue(ContactsContract.CommonDataKinds.Phone.TYPE, ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE)
                            .build())
                    }
                    contentResolver.applyBatch(ContactsContract.AUTHORITY, operations)
                    saved += batch.size
                }
                runOnUiThread { toast("تم حفظ $saved رقم على Gmail: $email") }
            } catch (failure: Exception) {
                runOnUiThread {
                    toast("تعذر حفظ الأرقام في $email: ${failure.message ?: "تحقق من صلاحيات جهات الاتصال."}")
                }
            }
        }.start()
    }

    private fun existingGoogleNumbers(email: String): Set<String> {
        val numbers = HashSet<String>()
        val selection = "${ContactsContract.RawContacts.ACCOUNT_TYPE}=? AND " +
            "${ContactsContract.RawContacts.ACCOUNT_NAME}=? AND ${ContactsContract.Data.MIMETYPE}=?"
        val args = arrayOf(
            "com.google",
            email,
            ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE
        )
        contentResolver.query(
            ContactsContract.Data.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.NUMBER),
            selection,
            args,
            null
        )?.use { cursor ->
            val index = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.NUMBER)
            while (cursor.moveToNext()) numbers.add(normalizePhone(cursor.getString(index)))
        } ?: error("تعذر قراءة جهات اتصال حساب Google.")
        return numbers
    }

    private fun hasContactsPermission(): Boolean =
        android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.M ||
            (checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED &&
                checkSelfPermission(Manifest.permission.WRITE_CONTACTS) == PackageManager.PERMISSION_GRANTED)

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == SAVE_PERMISSION) {
            if (savingRequested && grantResults.size == 2 && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                finishGmailSave()
            } else {
                savingRequested = false
                toast("تم رفض صلاحية جهات الاتصال.")
            }
        }
    }

    private fun startExport(format: String) {
        if (visibleNumbers.isEmpty()) {
            toast("لا توجد أرقام لتصديرها.")
            return
        }
        pendingExport = format
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (format == "vcf") "text/vcard" else "text/csv"
            putExtra(Intent.EXTRA_TITLE, if (format == "vcf") "halabi-numbers.vcf" else "halabi-numbers.csv")
        }
        startActivityForResult(intent, EXPORT_FILE)
    }

    private fun writeExport(uri: Uri, format: String) {
        try {
            contentResolver.openOutputStream(uri)?.use { output ->
                OutputStreamWriter(output, Charsets.UTF_8).use { writer ->
                    if (format == "csv") {
                        writer.append("name,phone\r\n")
                        visibleNumbers.sorted().forEachIndexed { index, number ->
                            writer.append("Car-${index + 1},")
                                .append("\"").append(number.replace("\"", "\"\"")).append("\"\r\n")
                        }
                    } else {
                        visibleNumbers.sorted().forEachIndexed { index, number ->
                            writer.append("BEGIN:VCARD\r\nVERSION:3.0\r\n")
                                .append("FN:Car-${index + 1}\r\n")
                                .append("TEL;TYPE=CELL:").append(number).append("\r\nEND:VCARD\r\n")
                        }
                    }
                }
            } ?: error("تعذر إنشاء ملف التصدير.")
            toast("تم إنشاء ملف التصدير.")
        } catch (_: Exception) {
            toast("تعذر حفظ ملف التصدير.")
        }
    }

    private fun copyAll() {
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Halabi Numbers", visibleNumbers.sorted().joinToString("\n")))
        toast("تم نسخ ${visibleNumbers.size} رقم.")
    }

    private fun launchDocumentPicker(requestCode: Int, mimeType: String) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mimeType
        }
        startActivityForResult(intent, requestCode)
    }

    private fun takeReadPermission(data: Intent, uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(uri, data.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            // Some document providers grant only a temporary read permission.
        }
    }

    private fun displayName(uri: Uri): String? {
        var name: String? = null
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) name = cursor.getString(0)
        }
        return name
    }

    private fun normalizePhone(value: String): String = value.filter(Char::isDigit).trimStart('0')

    private fun cleanupTemporaryFiles() {
        cacheDir.listFiles()?.filter {
            it.name.startsWith("halabi-") &&
                (it.name.endsWith(".db") || it.name.endsWith(".backup"))
        }?.forEach { it.delete() }
    }

    private fun pageRoot(): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(18), dp(20), dp(18), dp(24))
        }

    private fun addHeader(parent: LinearLayout, title: String, subtitle: String, back: Boolean = false) {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        if (back) {
            header.addView(secondaryButton("رجوع") { onBackPressed() }, wrap().apply {
                marginEnd = dp(10)
            })
        }
        val brand = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        brand.addView(label(title, 21, GREEN, bold = true), matchWrap())
        brand.addView(label(subtitle, 12, LIGHT_GREY), topMargin(3))
        header.addView(brand, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        parent.addView(header, topMargin(4))
        val divider = View(this).apply { setBackgroundColor(GREEN) }
        parent.addView(divider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
            topMargin = dp(14)
            bottomMargin = dp(18)
        })
    }

    private fun scrollPage(content: LinearLayout): ScrollView =
        ScrollView(this).apply {
            setFillViewport(true)
            setBackgroundColor(BLACK)
            applySystemInsets(this)
            addView(content)
        }

    private fun applySystemInsets(view: View) {
        val left = view.paddingLeft
        val top = view.paddingTop
        val right = view.paddingRight
        val bottom = view.paddingBottom
        view.setOnApplyWindowInsetsListener { target, insets ->
            var insetLeft = 0
            var insetTop = 0
            var insetRight = 0
            var insetBottom = 0
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
                insetLeft = bars.left
                insetTop = bars.top
                insetRight = bars.right
                insetBottom = bars.bottom
            } else {
                @Suppress("DEPRECATION")
                val systemInsets = insets
                insetLeft = systemInsets.systemWindowInsetLeft
                insetTop = systemInsets.systemWindowInsetTop
                insetRight = systemInsets.systemWindowInsetRight
                insetBottom = systemInsets.systemWindowInsetBottom
            }
            target.setPadding(left + insetLeft, top + insetTop, right + insetRight, bottom + insetBottom)
            insets
        }
        view.requestApplyInsets()
    }

    private fun addTitle(parent: LinearLayout, title: String, subtitle: String) {
        parent.addView(label(title, 22, WHITE, bold = true), matchWrap())
        parent.addView(label(subtitle, 14, LIGHT_GREY), topMargin(5))
    }

    private fun addInfoCard(parent: LinearLayout, text: String) {
        val info = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = rounded(CARD, GREEN, 1)
        }
        info.addView(label(text, 13, LIGHT_GREY), matchWrap())
        parent.addView(info, topMargin(10))
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(15), dp(14), dp(15), dp(14))
        background = rounded(CARD, GREEN, 1)
    }

    private fun actionButton(text: String, action: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            textSize = 15f
            isAllCaps = false
            setTextColor(BLACK)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            backgroundTintList = ColorStateList.valueOf(BRIGHT_GREEN)
            setOnClickListener { action() }
        }

    private fun secondaryButton(text: String, action: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            textSize = 13f
            isAllCaps = false
            setTextColor(BRIGHT_GREEN)
            background = rounded(CARD, GREEN, 1)
            setOnClickListener { action() }
        }

    private fun label(text: String, size: Int, color: Int, bold: Boolean = false): TextView =
        TextView(this).apply {
            this.text = text
            textSize = size.toFloat()
            setTextColor(color)
            if (bold) typeface = android.graphics.Typeface.DEFAULT_BOLD
        }

    private fun rounded(color: Int, stroke: Int, width: Int) =
        android.graphics.drawable.GradientDrawable().apply {
            setColor(color)
            setStroke(dp(width), stroke)
            cornerRadius = dp(14).toFloat()
        }

    private fun topMargin(value: Int) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = dp(value) }

    private fun matchWrap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun wrap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    companion object {
        private const val BLACK = 0xFF000000.toInt()
        private const val CARD = 0xFF161616.toInt()
        private const val DARK_GREY = 0xFF252525.toInt()
        private const val DARK_SELECTED = 0xFF102619.toInt()
        private const val GREEN = 0xFF1DB954.toInt()
        private const val BRIGHT_GREEN = 0xFF25D366.toInt()
        private const val WHITE = 0xFFFFFFFF.toInt()
        private const val LIGHT_GREY = 0xFFB0B0B0.toInt()
        private const val MUTED = 0xFF707070.toInt()
        private const val PICK_BACKUP = 100
        private const val PICK_CRYPT14_KEY = 101
        private const val PICK_ACCOUNT = 102
        private const val EXPORT_FILE = 103
        private const val SAVE_PERMISSION = 104
    }
}
