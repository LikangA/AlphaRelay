package com.alpharelay.camera

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.mtp.MtpConstants
import android.mtp.MtpDevice
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors

/**
 * 相机连接层。
 *
 * 所有 MTP 调用都被串行化到一个专用线程：android.mtp.MtpDevice 不是线程安全的，
 * 而且一条 USB 会话上并发发 PTP 命令会直接错乱。
 */
object CameraHub {

    enum class Phase { IDLE, NEED_PERMISSION, CONNECTING, READY, ERROR }

    data class Storage(val id: Int, val label: String, val total: Long, val free: Long)

    data class Link(
        val phase: Phase = Phase.IDLE,
        val model: String = "",
        val message: String = "",
        val storages: List<Storage> = emptyList()
    )

    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "mtp-io") }
    private val dispatcher = executor.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    private val _link = MutableStateFlow(Link())
    val link: StateFlow<Link> = _link.asStateFlow()

    private var app: Context? = null
    private var device: MtpDevice? = null
    private var storageId: Int = 0

    fun init(context: Context) {
        if (app == null) app = context.applicationContext
    }

    private fun manager(): UsbManager? = app?.getSystemService(Context.USB_SERVICE) as? UsbManager

    fun isMtpDevice(d: UsbDevice): Boolean {
        for (i in 0 until d.interfaceCount) {
            val itf = d.getInterface(i)
            if (itf.interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE &&
                itf.interfaceSubclass == 1 &&
                itf.interfaceProtocol == 1
            ) {
                return true
            }
        }
        return false
    }

    fun findDevice(): UsbDevice? = manager()?.deviceList?.values?.firstOrNull { isMtpDevice(it) }

    fun hasPermission(d: UsbDevice): Boolean = manager()?.hasPermission(d) == true

    fun isReady(): Boolean = _link.value.phase == Phase.READY

    suspend fun connect(target: UsbDevice): Boolean = withContext(dispatcher) {
        closeQuietly()
        _link.value = Link(phase = Phase.CONNECTING, message = "正在建立 MTP 会话…")

        val mgr = manager()
        if (mgr == null) {
            _link.value = Link(phase = Phase.ERROR, message = "USB 服务不可用")
            return@withContext false
        }
        if (!mgr.hasPermission(target)) {
            _link.value = Link(phase = Phase.NEED_PERMISSION, message = "请允许 App 访问相机")
            return@withContext false
        }

        val connection = try {
            mgr.openDevice(target)
        } catch (e: Exception) {
            Diag.error("usb", "openDevice 抛异常", e)
            null
        }
        if (connection == null) {
            Diag.error("usb", "openDevice 返回 null，设备可能被占用")
            _link.value = Link(phase = Phase.ERROR, message = "打不开 USB 设备，请拔插数据线重试")
            return@withContext false
        }

        val dev = MtpDevice(target)
        val opened = try {
            dev.open(connection)
        } catch (e: Exception) {
            false
        }
        if (!opened) {
            runCatching { connection.close() }
            Diag.error("mtp", "MTP open() 返回 false")
            _link.value = Link(
                phase = Phase.ERROR,
                message = "MTP 会话建立失败。请在相机上把 USB 连接设为 MTP，并关掉「智能手机控制」。"
            )
            return@withContext false
        }
        device = dev

        // 刚建立会话时部分相机还读不到存储卡，重试几次
        var storages = readStorages(dev)
        var attempt = 0
        while (storages.isEmpty() && attempt < 6) {
            try {
                Thread.sleep(300)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            storages = readStorages(dev)
            attempt++
        }
        if (storages.isEmpty()) {
            closeQuietly()
            Diag.error("mtp", "6 次重试后仍读不到存储卡")
            _link.value = Link(phase = Phase.ERROR, message = "读不到存储卡，请确认卡已插入，且相机处于 MTP 模式")
            return@withContext false
        }

        storageId = storages.first().id
        val model = runCatching { dev.deviceInfo?.model ?: "" }.getOrDefault("")
        Diag.info("mtp", "连接成功 model=$model storages=${storages.size} storageId=$storageId")
        fullDownloadBudget = 400
        _link.value = Link(phase = Phase.READY, model = model, storages = storages)
        true
    }

    private fun readStorages(dev: MtpDevice): List<Storage> {
        val ids = try {
            dev.storageIds
        } catch (e: Exception) {
            null
        } ?: return emptyList()

        val result = ArrayList<Storage>(ids.size)
        for (id in ids) {
            val info = try {
                dev.getStorageInfo(id)
            } catch (e: Exception) {
                null
            } ?: continue
            val label = (info.description ?: "").ifBlank { "存储卡" }
            result.add(Storage(id, label, info.maxCapacity.toLong(), info.freeSpace.toLong()))
        }
        return result
    }

    /** 完整枚举：每 200 个文件回吐一次；每个对象之间让出 USB 线程，缩略图请求可以插进来。 */
    suspend fun listFiles(onProgress: ((List<CameraFile>) -> Unit)? = null): List<CameraFile> {
        val roots = withContext(dispatcher) {
            val dev = device
            if (dev == null || storageId == 0) null else queryRoots(dev)
        } ?: return emptyList()

        val out = ArrayList<CameraFile>(1024)
        val seen = HashSet<Int>(1024)
        scanCount = 0
        scanAborted = false
        scanStart = System.currentTimeMillis()
        scanDeadline = scanStart + SCAN_BUDGET_MS
        lastScanObject = ""
        Diag.info("scan", "开始扫卡：根节点 ${roots.size} 个")
        // handle 一般是按建档顺序递增的，倒着走能先碰到最新拍的那批，
        // 这样「边扫边显示」和「优先缓存新照片预览」都从最新的开始。
        for (handle in roots.reversed()) {
            try {
                walkFiles(handle, 0, seen, out, onProgress)
            } catch (e: Exception) {
                // 一个根节点出问题不能拖垮整次扫描
                Diag.error("scan", "根节点 handle=$handle 扫描异常，跳过继续", e)
            }
        }

        val seconds = (System.currentTimeMillis() - scanStart) / 1000
        lastScanAborted = scanAborted
        if (scanAborted) {
            Diag.info("scan", "扫描超时中断：已读 ${out.size} 个，用时 ${seconds}s")
        } else {
            Diag.info("mtp", "枚举完成，共 ${out.size} 个文件，用时 ${seconds}s")
        }
        out.sortWith(compareByDescending<CameraFile> { it.modifiedSec }.thenByDescending { it.name })
        return out
    }

    /** 规范写法是父节点传 -1 取根；少数机型不支持，退化成取「全部对象」。 */
    private fun queryRoots(dev: MtpDevice): IntArray? {
        val roots = try {
            dev.getObjectHandles(storageId, 0, -1)
        } catch (e: Exception) {
            null
        }
        if (roots != null && roots.isNotEmpty()) return roots
        return try {
            dev.getObjectHandles(storageId, 0, 0)
        } catch (e: Exception) {
            null
        }
    }

    private sealed class ScanNode {
        class FileNode(val file: CameraFile) : ScanNode()
        class FolderNode(val name: String, val children: IntArray) : ScanNode()
    }

    /**
     * 每个对象单独一次 withContext：读完一个对象就回到调用方线程，
     * USB 线程空出来给缩略图/界面请求插队。整个扫描不能在 USB 线程上连跑，
     * 否则缩略图要等整张卡扫完才出，用户看到的就是"预览不出来"。
     */
    private suspend fun walkFiles(
        handle: Int,
        depth: Int,
        seen: MutableSet<Int>,
        out: MutableList<CameraFile>,
        onProgress: ((List<CameraFile>) -> Unit)?
    ) {
        if (out.size >= 8000) return
        if (!seen.add(handle)) return
        if (scanAborted) return

        // 相机不响应时别把用户永远挂住：超预算就带着已有结果收工。
        if (System.currentTimeMillis() > scanDeadline) {
            scanAborted = true
            return
        }

        // 在调用方线程（Main）上暂停，让界面刷新和已排队的缩略图请求有机会跑
        scanCount++
        if (scanCount % 25 == 0) delay(2)

        val node: ScanNode? = withContext(dispatcher) {
            val dev = device
            val sid = storageId
            if (dev == null || sid == 0) return@withContext null
            try {
                val info = dev.getObjectInfo(handle)
                if (info == null) {
                    Diag.error("scan", "getObjectInfo(handle=$handle) 返回 null，跳过")
                    return@withContext null
                }
                if (info.format == MtpConstants.FORMAT_ASSOCIATION) {
                    if (depth >= 8) return@withContext null
                    val children = dev.getObjectHandles(sid, 0, handle)
                    if (children == null) {
                        Diag.error("scan", "getObjectHandles(handle=$handle) 返回 null，跳过")
                        return@withContext null
                    }
                    ScanNode.FolderNode(info.name ?: "?", children)
                } else {
                    val name = info.name ?: return@withContext null
                    ScanNode.FileNode(
                        CameraFile(
                            handle = handle,
                            name = name,
                            size = info.compressedSize.toLong(),
                            modifiedSec = info.dateModified.toLong(),
                            width = info.imagePixWidth,
                            height = info.imagePixHeight,
                            kind = Formats.kindOf(name)
                        )
                    )
                }
            } catch (e: Exception) {
                // 单个对象出错只记录并跳过，绝不中断整次扫卡
                Diag.error("scan", "对象 handle=$handle 处理失败（上一个成功: $lastScanObject），跳过继续", e)
                null
            }
        }

        when (node) {
            is ScanNode.FileNode -> {
                out.add(node.file)
                lastScanObject = "${node.file.name}(handle=${node.file.handle})"
                if (out.size % 200 == 0) {
                    val seconds = (System.currentTimeMillis() - scanStart) / 1000
                    Diag.info("scan", "已读 ${out.size} 个文件，用时 ${seconds}s，最近 $lastScanObject")
                    if (onProgress != null) onProgress(ArrayList(out))
                }
            }
            is ScanNode.FolderNode -> {
                Diag.info("scan", "进入 ${node.name}（${node.children.size} 项）")
                for (child in node.children.reversed()) {
                    try {
                        walkFiles(child, depth + 1, seen, out, onProgress)
                    } catch (e: Exception) {
                        Diag.error("scan", "子对象 handle=$child 扫描异常，跳过继续", e)
                    }
                }
            }
            null -> Unit
        }
    }

    /** 轻量枚举：只比对 handle，不取每个文件的 info，用于「即拍即传」轮询。 */
    suspend fun listHandles(): Set<Int> = withContext(dispatcher) {
        val dev = device ?: return@withContext emptySet()
        if (storageId == 0) return@withContext emptySet()

        val roots = queryRoots(dev) ?: return@withContext emptySet()
        val out = HashSet<Int>(2048)
        for (handle in roots) collectHandles(dev, handle, 0, out)
        out
    }

    private fun collectHandles(dev: MtpDevice, handle: Int, depth: Int, out: MutableSet<Int>) {
        if (depth > 8) return
        val children = try {
            dev.getObjectHandles(storageId, 0, handle)
        } catch (e: Exception) {
            null
        }
        if (children != null && children.isNotEmpty()) {
            for (child in children) collectHandles(dev, child, depth + 1, out)
            return
        }
        val info = try {
            dev.getObjectInfo(handle)
        } catch (e: Exception) {
            null
        } ?: return
        if (info.format == MtpConstants.FORMAT_ASSOCIATION) return
        out.add(handle)
    }

    suspend fun infoOf(handles: List<Int>): List<CameraFile> = withContext(dispatcher) {
        val dev = device ?: return@withContext emptyList()
        val result = ArrayList<CameraFile>(handles.size)
        for (handle in handles) {
            val info = try {
                dev.getObjectInfo(handle)
            } catch (e: Exception) {
                null
            } ?: continue
            val name = info.name ?: continue
            result.add(
                CameraFile(
                    handle = handle,
                    name = name,
                    size = info.compressedSize.toLong(),
                    modifiedSec = info.dateModified.toLong(),
                    width = info.imagePixWidth,
                    height = info.imagePixHeight,
                    kind = Formats.kindOf(name)
                )
            )
        }
        result
    }

    /**
     * 取缩略图。三级兜底：
     * 1. MTP 自带的 GetThumb（最快，多数相机有）；
     * 2. 只读文件头部，从 TIFF/EXIF 里抠内嵌预览（RAW 读 6MB，JPEG/HEIF 读 256KB）；
     * 3. 都没有就返回 null，界面显示占位图。
     */
    suspend fun thumbnailBytes(f: CameraFile, allowFullDownload: Boolean = false): ByteArray? = withContext(dispatcher) {
        val dev = device ?: return@withContext null

        val thumb = try {
            dev.getThumbnail(f.handle)
        } catch (e: Exception) {
            null
        }
        if (thumb != null && thumb.size > 512) {
            logThumb(f, "mtp=${thumb.size}")
            return@withContext thumb
        }

        // 从小到大试：多数机身的内嵌预览就藏在文件很靠前的位置，
        // 先读 384KB 往往就够，命中不了再逐步加大，避免每张都读 6MB。
        val caps = when (f.kind) {
            FileKind.RAW -> longArrayOf(384L * 1024L, 1536L * 1024L, 6L * 1024L * 1024L)
            FileKind.JPEG, FileKind.HEIF -> longArrayOf(128L * 1024L, 384L * 1024L)
            else -> longArrayOf(64L * 1024L)
        }
        for (cap in caps) {
            val readSize = minOf(f.size.coerceAtLeast(0L), cap).toInt()
            if (readSize <= 16 * 1024) continue
            val buffer = ByteArray(readSize)
            val read = try {
                dev.getPartialObject(f.handle, 0L, readSize.toLong(), buffer)
            } catch (e: Exception) {
                -1L
            }
            if (read <= 0L) {
                logThumb(f, "partial 不支持")
                break
            }
            val jpeg = PreviewExtractor.extract(buffer, read.toInt())
            if (jpeg != null) {
                logThumb(f, "partial=$read preview=${jpeg.size}")
                return@withContext jpeg
            }
            if (read < readSize) break
        }

        // 最后一招：这台机器既不支持 GetThumb 也不支持 GetPartialObject 时，
        // 只能把整份文件读下来再抠预览。慢，但至少能出图，且只对「正在看」和「最新的一批」做。
        if (allowFullDownload && f.kind != FileKind.VIDEO && fullDownloadBudget > 0 && f.size in 1L..MAX_FULL_THUMB_BYTES) {
            val ctx = app
            if (ctx != null) {
                fullDownloadBudget--
                val temp = File(ctx.cacheDir, "thumb_${f.handle}.bin")
                try {
                    val mode = ParcelFileDescriptor.MODE_CREATE or
                        ParcelFileDescriptor.MODE_WRITE_ONLY or
                        ParcelFileDescriptor.MODE_TRUNCATE
                    ParcelFileDescriptor.open(temp, mode).use { pfd ->
                        dev.importFile(f.handle, pfd)
                    }
                    val raw = temp.readBytes()
                    val jpeg = if (f.kind == FileKind.RAW) PreviewExtractor.extract(raw) else raw
                    if (jpeg != null) {
                        logThumb(f, "full=${raw.size} preview=${jpeg.size}")
                        return@withContext jpeg
                    }
                    logThumb(f, "full=${raw.size} 无预览")
                } catch (e: Exception) {
                    Diag.error("thumb", "整份读取 ${f.name} 失败", e)
                } finally {
                    runCatching { temp.delete() }
                }
            }
        }

        logThumb(f, "无内嵌预览")
        null
    }

    private var fullDownloadBudget = 400
    private val MAX_FULL_THUMB_BYTES = 80L * 1024L * 1024L

    private var thumbLogCount = 0
    private var scanCount = 0
    private var scanStart = 0L
    private var scanDeadline = 0L
    private var scanAborted = false
    private var lastScanObject = ""

    /** 扫卡总预算；超过就带着已读到的结果返回，并把 lastScanAborted 置为 true。 */
    private const val SCAN_BUDGET_MS = 180_000L

    /** 上一次扫描是否因超时被截断，界面据此提示用户。 */
    @Volatile
    var lastScanAborted = false
        private set

    private fun logThumb(f: CameraFile, text: String) {
        if (thumbLogCount >= 4) return
        thumbLogCount++
        Diag.info("thumb", "${f.name} [${f.kind.label}] ${f.size}B -> $text")
    }

    suspend fun download(f: CameraFile, dest: File): Boolean = withContext(dispatcher) {
        val dev = device ?: return@withContext false
        dest.parentFile?.mkdirs()
        try {
            val mode = ParcelFileDescriptor.MODE_CREATE or
                ParcelFileDescriptor.MODE_WRITE_ONLY or
                ParcelFileDescriptor.MODE_TRUNCATE
            // importFile(handle, ParcelFileDescriptor) 在 SDK 里是 void，
            // 别拿它的返回值当成功标志，直接看落地文件大小。
            ParcelFileDescriptor.open(dest, mode).use { pfd ->
                dev.importFile(f.handle, pfd)
            }
            dest.exists() && dest.length() > 0L
        } catch (e: Exception) {
            Diag.error("download", "读取 ${f.name} 失败", e)
            false
        }
    }

    fun onDeviceDetached() {
        scope.launch {
            closeQuietly()
            _link.value = Link(phase = Phase.IDLE, message = "相机已断开")
        }
    }

    fun claimNoPermission() {
        _link.value = Link(phase = Phase.NEED_PERMISSION, message = "没有 USB 访问权限")
    }

    private fun closeQuietly() {
        val old = device
        device = null
        storageId = 0
        if (old != null) runCatching { old.close() }
    }
}
