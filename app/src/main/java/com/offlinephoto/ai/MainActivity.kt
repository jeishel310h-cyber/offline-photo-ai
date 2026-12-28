package com.offlinephoto.ai

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread
import kotlin.math.max

class MainActivity : Activity() {
    private lateinit var editor: EditorView
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private val buttons = ArrayList<Button>()
    private var original: Bitmap? = null
    private val history = ArrayList<Bitmap>()
    private var strength = 70
    private var cameraUri: Uri? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cameraUri = savedInstanceState?.getString("camera")?.let { Uri.parse(it) }

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.layoutDirection = View.LAYOUT_DIRECTION_RTL
        root.setBackgroundColor(Color.parseColor("#101418"))
        root.setPadding(20, 20, 20, 20)
        root.fitsSystemWindows = true

        status = label("یک عکس از گالری انتخاب کن یا با دوربین بگیر")
        status.gravity = Gravity.CENTER
        root.addView(status)

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        progress.visibility = View.INVISIBLE
        root.addView(progress)

        editor = EditorView(this)
        root.addView(editor, LinearLayout.LayoutParams(-1, 0, 1f))

        root.addView(label("اندازه قلم"))
        root.addView(slider(120, 40) { editor.brush = (it + 10).toFloat() })
        root.addView(label("شدت افزایش کیفیت"))
        root.addView(slider(100, strength) { strength = it })

        root.addView(row(button("گالری") { pick() }, button("دوربین") { camera() }, button("ذخیره") { save() }))
        root.addView(row(button("حذف شیء") { removeObject() }, button("افزایش کیفیت") { enhance() }))
        root.addView(row(
            button("پاک کردن قلم") { editor.undoStroke() },
            button("برگشت") { undo() },
            button("قبل / بعد") { editor.compare = !editor.compare }
        ))
        setContentView(root)
    }

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        setTextColor(Color.WHITE)
        textSize = 14f
    }

    private fun slider(maximum: Int, start: Int, change: (Int) -> Unit) = SeekBar(this).apply {
        max = maximum
        progress = start
        change(start)
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) = change(value)
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
    }

    private fun button(text: String, action: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        setOnClickListener { action() }
        buttons.add(this)
    }

    private fun row(vararg items: Button) = LinearLayout(this).apply {
        for (item in items) addView(item, LinearLayout.LayoutParams(0, -2, 1f))
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun pick() {
        val intent = Intent(Intent.ACTION_GET_CONTENT).setType("image/*")
        startActivityForResult(intent, 1)
    }

    private fun newImage(name: String): Uri? {
        val values = ContentValues()
        values.put(MediaStore.Images.Media.DISPLAY_NAME, name)
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
        values.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/OfflinePhotoAI")
        return contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
    }

    private fun camera() {
        try {
            cameraUri = newImage("camera_${System.currentTimeMillis()}.jpg")
            val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
            intent.putExtra(MediaStore.EXTRA_OUTPUT, cameraUri)
            intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            startActivityForResult(intent, 2)
        } catch (e: Exception) {
            toast("دوربین باز نشد")
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("camera", cameraUri?.toString())
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) {
            if (requestCode == 2) cameraUri?.let { contentResolver.delete(it, null, null) }
            return
        }
        val uri = (if (requestCode == 1) data?.data else cameraUri) ?: return
        try {
            val source = ImageDecoder.createSource(contentResolver, uri)
            val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val long = max(info.size.width, info.size.height)
                if (long > 2048) decoder.setTargetSize(
                    max(1, info.size.width * 2048 / long), max(1, info.size.height * 2048 / long)
                )
            }.copy(Bitmap.Config.ARGB_8888, false)
            original = bitmap
            history.clear()
            editor.compare = false
            editor.show(bitmap, bitmap)
            status.text = "برای حذف، با انگشت روی شیء بکش و «حذف شیء» را بزن"
        } catch (e: Exception) {
            toast("عکس باز نشد")
        }
    }

    private fun work(title: String, job: ((Int) -> Unit) -> Bitmap) {
        val current = editor.image ?: return toast("اول یک عکس انتخاب کن")
        buttons.forEach { it.isEnabled = false }
        editor.busy = true
        editor.compare = false
        status.text = title
        progress.visibility = View.VISIBLE
        progress.isIndeterminate = true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        thread {
            var result: Bitmap? = null
            var error: String? = null
            try {
                result = job { value ->
                    runOnUiThread {
                        progress.isIndeterminate = false
                        progress.progress = value
                        status.text = "$title $value%"
                    }
                }
            } catch (e: OutOfMemoryError) {
                error = "حافظه گوشی کم آمد. برنامه‌های دیگر را ببند"
            } catch (e: Exception) {
                error = "خطا: ${e.message}"
            }
            runOnUiThread {
                buttons.forEach { it.isEnabled = true }
                editor.busy = false
                progress.visibility = View.INVISIBLE
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                val done = result
                if (done != null) {
                    history.add(current)
                    if (history.size > 3) history.removeAt(0)
                    editor.show(done, original ?: current)
                    status.text = "انجام شد. «قبل / بعد» را بزن تا مقایسه کنی"
                } else {
                    status.text = error ?: "خطا"
                }
            }
        }
    }

    private fun removeObject() {
        val image = editor.image ?: return toast("اول یک عکس انتخاب کن")
        val mask = editor.mask ?: return
        if (!editor.hasMask()) return toast("اول روی شیء بکش")
        work("در حال حذف… ممکن است کمی طول بکشد") { Ai.remove(applicationContext, image, mask) }
    }

    private fun enhance() {
        val image = editor.image ?: return toast("اول یک عکس انتخاب کن")
        val amount = strength / 100f
        work("در حال افزایش کیفیت…") { report -> Ai.enhance(applicationContext, image, amount, report) }
    }

    private fun undo() {
        if (history.isEmpty()) return toast("چیزی برای برگشت نیست")
        val previous = history.removeAt(history.lastIndex)
        editor.show(previous, original ?: previous)
    }

    private fun save() {
        val image = editor.image ?: return toast("اول یک عکس انتخاب کن")
        try {
            val uri = newImage("photo_${System.currentTimeMillis()}.jpg")!!
            contentResolver.openOutputStream(uri)!!.use { image.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            toast("در گالری ذخیره شد (پوشه OfflinePhotoAI)")
        } catch (e: Exception) {
            toast("ذخیره نشد")
        }
    }
}
