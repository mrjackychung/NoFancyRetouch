package com.mrjackychung.nofancyretouch

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.slider.Slider
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var liquify: LiquifyView
    private lateinit var hint: TextView
    private lateinit var btnUndo: Button
    private lateinit var btnReset: Button
    private lateinit var btnSave: Button
    private lateinit var btnCompare: Button
    private lateinit var sliderBrightness: Slider

    private val io = Executors.newSingleThreadExecutor()

    private val picker = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri -> if (uri != null) loadImage(uri) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        liquify = findViewById(R.id.liquifyView)
        hint = findViewById(R.id.hint)
        btnUndo = findViewById(R.id.btnUndo)
        btnReset = findViewById(R.id.btnReset)
        btnSave = findViewById(R.id.btnSave)
        btnCompare = findViewById(R.id.btnCompare)
        sliderBrightness = findViewById(R.id.sliderBrightness)

        findViewById<Button>(R.id.btnPick).setOnClickListener {
            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        hint.setOnClickListener { findViewById<Button>(R.id.btnPick).performClick() }

        val sliderSize = findViewById<Slider>(R.id.sliderSize)
        sliderSize.addOnChangeListener { _, v, _ ->
            liquify.brushRadiusDp = v
            liquify.showBrushPreview()
        }
        sliderSize.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) = liquify.pinBrushPreview()
            override fun onStopTrackingTouch(slider: Slider) = liquify.releaseBrushPreview()
        })
        findViewById<Slider>(R.id.sliderStrength).addOnChangeListener { _, v, _ ->
            liquify.strength = v
        }
        sliderBrightness.addOnChangeListener { _, v, _ ->
            liquify.brightness = v
            refreshButtons()
        }

        btnUndo.setOnClickListener { liquify.undo() }
        btnReset.setOnClickListener {
            liquify.reset()
            sliderBrightness.value = 0f
        }
        btnSave.setOnClickListener { save() }

        btnCompare.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> liquify.showOriginal = true
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    liquify.showOriginal = false
                    v.performClick()
                }
            }
            true
        }

        liquify.onHistoryChanged = { refreshButtons() }
        refreshButtons()
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    // Lets the app appear in Google Photos' Share / Edit with / Open with lists.
    @Suppress("DEPRECATION")
    private fun handleIntent(intent: Intent?) {
        val uri: Uri? = when (intent?.action) {
            Intent.ACTION_SEND -> intent.getParcelableExtra(Intent.EXTRA_STREAM)
            Intent.ACTION_VIEW, Intent.ACTION_EDIT -> intent.data
            else -> null
        }
        if (uri != null) loadImage(uri)
    }

    private fun refreshButtons() {
        val has = liquify.hasImage
        btnUndo.isEnabled = liquify.canUndo
        btnReset.isEnabled = has && (liquify.canUndo || liquify.brightness != 0f)
        btnSave.isEnabled = has
        btnCompare.isEnabled = has
    }

    private fun loadImage(uri: Uri) {
        io.execute {
            try {
                val source = ImageDecoder.createSource(contentResolver, uri)
                val bm = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val longSide = max(info.size.width, info.size.height)
                    if (longSide > MAX_SIDE) {
                        val s = MAX_SIDE.toFloat() / longSide
                        decoder.setTargetSize(
                            (info.size.width * s).roundToInt().coerceAtLeast(1),
                            (info.size.height * s).roundToInt().coerceAtLeast(1)
                        )
                    }
                }
                runOnUiThread {
                    liquify.setImage(bm)
                    sliderBrightness.value = 0f
                    hint.visibility = View.GONE
                    refreshButtons()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, R.string.load_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun save() {
        val result: Bitmap = liquify.renderResult() ?: return
        btnSave.isEnabled = false
        io.execute {
            val ok = try {
                val name = "NoFancyRetouch_" +
                    SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/NoFancyRetouch")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val resolver = contentResolver
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: error("insert failed")
                resolver.openOutputStream(uri)!!.use {
                    result.compress(Bitmap.CompressFormat.JPEG, 95, it)
                }
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                true
            } catch (e: Exception) {
                false
            } finally {
                result.recycle()
            }
            runOnUiThread {
                btnSave.isEnabled = true
                Toast.makeText(
                    this,
                    if (ok) R.string.saved else R.string.save_failed,
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    companion object {
        private const val MAX_SIDE = 4096
    }
}
