package com.autismprime.animationmaker

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import com.autismprime.animationmaker.databinding.ActivityMainBinding
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicLong

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: FrameAdapter
    private lateinit var itemTouchHelper: ItemTouchHelper

    private var fps = 12
    private val nextId = AtomicLong(0)
    private var isExporting = false
    private var musicUri: Uri? = null

    private val pickImages =
        registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
            if (uris.isNotEmpty()) addFrames(uris)
        }

    private val pickFolder =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
            if (treeUri != null) addFolder(treeUri)
        }

    private val pickMusic =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) setMusic(uri)
        }

    private var pendingExportPermissionRequest = false
    private val requestWritePermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startExport()
            } else {
                Toast.makeText(this, R.string.permission_needed, Toast.LENGTH_LONG).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupList()
        setupFpsControl()

        binding.buttonAddImages.setOnClickListener {
            try {
                pickImages.launch(
                    PickVisualMediaRequest(
                        ActivityResultContracts.PickVisualMedia.ImageOnly,
                        isOrderedSelection = true
                    )
                )
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(
                    this,
                    "No image picker is available on this device",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        binding.buttonAddFolder.setOnClickListener {
            try {
                pickFolder.launch(null)
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(
                    this,
                    "No folder picker is available on this device",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        binding.buttonAddMusic.setOnClickListener {
            try {
                pickMusic.launch(arrayOf("audio/*"))
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(
                    this,
                    "No file picker is available on this device",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        binding.buttonRemoveMusic.setOnClickListener { setMusic(null) }

        binding.buttonExport.setOnClickListener { onExportClicked() }

        setMusic(null)
        updateEmptyState()
    }

    private fun setupList() {
        adapter = FrameAdapter(
            onRemove = { position ->
                adapter.removeAt(position)
                updateEmptyState()
            },
            onStartDrag = { holder -> itemTouchHelper.startDrag(holder) }
        )
        binding.recyclerFrames.layoutManager = LinearLayoutManager(this)
        binding.recyclerFrames.adapter = adapter

        itemTouchHelper = ItemTouchHelper(DragCallback(adapter))
        itemTouchHelper.attachToRecyclerView(binding.recyclerFrames)
    }

    private fun setupFpsControl() {
        updateFpsLabel()
        binding.seekFps.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                fps = progress + 1 // SeekBar starts at 0; allow 1..30 fps
                updateFpsLabel()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
    }

    private fun updateFpsLabel() {
        binding.textFps.text = getString(R.string.fps_label, fps)
    }

    private fun addFrames(uris: List<Uri>) {
        val newItems = uris.map { FrameItem(nextId.getAndIncrement(), it) }
        adapter.submit(adapter.currentItems() + newItems)
        updateEmptyState()
    }

    /** Adds all images directly inside the picked folder, sorted by file name. */
    private fun addFolder(treeUri: Uri) {
        Thread {
            val images = try {
                listImagesInFolder(treeUri)
            } catch (e: Exception) {
                emptyList()
            }
            runOnUiThread {
                if (images.isEmpty()) {
                    Toast.makeText(this, R.string.no_images_in_folder, Toast.LENGTH_SHORT).show()
                } else {
                    addFrames(images)
                }
            }
        }.start()
    }

    private fun listImagesInFolder(treeUri: Uri): List<Uri> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            treeUri, DocumentsContract.getTreeDocumentId(treeUri)
        )
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        val found = mutableListOf<Pair<String, Uri>>()
        contentResolver.query(childrenUri, projection, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val mime = c.getString(2) ?: continue
                if (!mime.startsWith("image/")) continue
                val name = c.getString(1) ?: ""
                val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, c.getString(0))
                found += name to uri
            }
        }
        return found.sortedWith { a, b -> naturalCompare(a.first, b.first) }.map { it.second }
    }

    /** Compares names so that embedded numbers sort numerically ("img2" < "img10"). */
    private fun naturalCompare(a: String, b: String): Int {
        val chunk = Regex("\\d+|\\D+")
        val ca = chunk.findAll(a).map { it.value }.toList()
        val cb = chunk.findAll(b).map { it.value }.toList()
        for (i in 0 until minOf(ca.size, cb.size)) {
            val x = ca[i]
            val y = cb[i]
            val cmp = if (x[0].isDigit() && y[0].isDigit()) {
                val nx = x.trimStart('0')
                val ny = y.trimStart('0')
                if (nx.length != ny.length) nx.length - ny.length else nx.compareTo(ny)
            } else {
                x.compareTo(y, ignoreCase = true)
            }
            if (cmp != 0) return cmp
        }
        return ca.size - cb.size
    }

    private fun setMusic(uri: Uri?) {
        musicUri = uri
        if (uri == null) {
            binding.textMusic.text = getString(R.string.no_music)
            binding.buttonRemoveMusic.visibility = View.GONE
        } else {
            binding.textMusic.text = displayName(uri)
            binding.buttonRemoveMusic.visibility = View.VISIBLE
        }
    }

    private fun displayName(uri: Uri): String =
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            ?: uri.lastPathSegment
            ?: ""

    private fun updateEmptyState() {
        val hasItems = adapter.itemCount > 0
        binding.recyclerFrames.visibility = if (hasItems) View.VISIBLE else View.GONE
        binding.textEmptyHint.visibility = if (hasItems) View.GONE else View.VISIBLE
    }

    private fun onExportClicked() {
        if (isExporting) return
        if (adapter.itemCount < 2) {
            Toast.makeText(this, R.string.need_at_least_two, Toast.LENGTH_SHORT).show()
            return
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestWritePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        startExport()
    }

    private fun startExport() {
        val frames = adapter.currentItems()
        val fpsAtExport = fps
        val musicAtExport = musicUri

        isExporting = true
        setExportUiEnabled(false)
        binding.progressExport.visibility = View.VISIBLE
        binding.progressExport.max = frames.size
        binding.progressExport.progress = 0
        binding.textStatus.visibility = View.VISIBLE
        binding.textStatus.text = getString(R.string.exporting)

        Thread {
            try {
                exportVideo(frames, fpsAtExport, musicAtExport) { done ->
                    runOnUiThread { binding.progressExport.progress = done }
                }
                runOnUiThread {
                    binding.textStatus.text = getString(R.string.export_success)
                    Toast.makeText(this, R.string.export_success, Toast.LENGTH_LONG).show()
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    binding.textStatus.text = getString(R.string.export_failed, t.message ?: "")
                    Toast.makeText(
                        this,
                        getString(R.string.export_failed, t.message ?: ""),
                        Toast.LENGTH_LONG
                    ).show()
                }
            } finally {
                runOnUiThread {
                    isExporting = false
                    setExportUiEnabled(true)
                    binding.progressExport.visibility = View.GONE
                }
            }
        }.start()
    }

    private fun setExportUiEnabled(enabled: Boolean) {
        binding.buttonExport.isEnabled = enabled
        binding.buttonAddImages.isEnabled = enabled
        binding.buttonAddFolder.isEnabled = enabled
        binding.buttonAddMusic.isEnabled = enabled
        binding.buttonRemoveMusic.isEnabled = enabled
    }

    /**
     * Runs on a background thread. Decodes each image, encodes to mp4, adds [music]
     * (cut to the video's length) if set, saves via MediaStore.
     */
    private fun exportVideo(
        frames: List<FrameItem>,
        fps: Int,
        music: Uri?,
        onProgress: (Int) -> Unit
    ) {
        // Target resolution: capped so encoding stays fast and memory-light,
        // based on the first frame's aspect ratio.
        val (firstW, firstH) = BitmapUtils.readDimensions(this, frames[0].uri)
        val maxDim = 1280
        val scale = minOf(1f, maxDim.toFloat() / maxOf(firstW, firstH))
        // H.264 requires even dimensions.
        var targetW = ((firstW * scale).toInt() / 2) * 2
        var targetH = ((firstH * scale).toInt() / 2) * 2
        if (targetW <= 0) targetW = 2
        if (targetH <= 0) targetH = 2

        val tempFile = File(cacheDir, "export_${System.currentTimeMillis()}.mp4")
        val encoder = VideoEncoder(tempFile, targetW, targetH, fps)
        encoder.start()
        try {
            frames.forEachIndexed { index, frame ->
                val bmp = BitmapUtils.decodeSampled(this, frame.uri, maxDim)
                    ?: throw IllegalStateException("Could not read an image")
                encoder.addFrame(bmp)
                bmp.recycle()
                onProgress(index + 1)
            }
        } finally {
            encoder.finish()
        }

        if (music == null) {
            saveToMovies(tempFile)
            tempFile.delete()
            return
        }

        runOnUiThread { binding.textStatus.text = getString(R.string.adding_music) }
        val audioFile = File(cacheDir, "music_${System.currentTimeMillis()}.m4a")
        val withMusicFile = File(cacheDir, "export_music_${System.currentTimeMillis()}.mp4")
        try {
            val videoDurationUs = AudioUtils.videoDurationUs(tempFile, fps)
            AudioUtils.transcodeToAac(this, music, audioFile, videoDurationUs)
            AudioUtils.mux(tempFile, audioFile, withMusicFile)
            saveToMovies(withMusicFile)
        } finally {
            tempFile.delete()
            audioFile.delete()
            withMusicFile.delete()
        }
    }

    private fun saveToMovies(sourceFile: File) {
        val name = "animationmaker_${System.currentTimeMillis()}.mp4"
        val resolver = contentResolver

        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/AnimationMaker")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }

        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }

        val uri = resolver.insert(collection, values)
            ?: throw IllegalStateException("Could not create output file")

        var out: OutputStream? = null
        try {
            out = resolver.openOutputStream(uri)
                ?: throw IllegalStateException("Could not open output stream")
            FileInputStream(sourceFile).use { input ->
                input.copyTo(out)
            }
        } finally {
            out?.close()
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        }
    }
}
