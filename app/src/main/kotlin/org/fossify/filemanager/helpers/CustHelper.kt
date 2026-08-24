package org.fossify.filemanager.helpers

/**
 * Handles detection, mounting, and remounting of the /cust (OEM customisation)
 * partition using plain `su -c` ProcessBuilder calls.
 *
 * All functions are BLOCKING — call from ensureBackgroundThread or a coroutine
 * with Dispatchers.IO.
 *
 * Device-specific diagnosis that led to this implementation
 * ──────────────────────────────────────────────────────────
 * • Block device : /dev/block/bootdevice/by-name/cust → /dev/block/sda28
 * • Filesystem   : ext4  (blkid confirmed, not erofs)
 * • HW RO flag   : 0     (blockdev --getro = 0, not bootloader-locked)
 * • SELinux      : Permissive
 * • Root cause   : '/' is mounted read-only (dm-verity / system-as-root),
 *                  so 'mkdir /cust' fails → 'mount → /cust' gets
 *                  "No such file or directory".
 *
 * Fix: try /cust as mount point first (works if it already exists from a
 * prior session). If mkdir /cust fails on the read-only rootfs, fall back
 * to /data/local/tmp/cust_mnt which is always writable.
 */
object CustHelper {

    // ── Mount-point candidates ────────────────────────────────────────────────

    private const val MP_PRIMARY  = "/cust"
    private const val MP_FALLBACK = "/data/local/tmp/cust_mnt"

    /**
     * The mount point that was actually used in this session.
     * Read by the fragment/activity after a successful mount.
     */
    var activeMountPoint: String = MP_PRIMARY
        private set

    // ── Result types ─────────────────────────────────────────────────────────

    sealed class ProbeResult {
        object NoRoot                          : ProbeResult()
        object NotFound                        : ProbeResult()
        data class IsErofs(val mp: String)     : ProbeResult()
        data class MountFailed(val err: String): ProbeResult()
        data class OK(val mp: String)          : ProbeResult()
    }

    // ── Root runner ───────────────────────────────────────────────────────────

    data class RunResult(val code: Int, val out: String, val err: String) {
        val success get() = code == 0
        val error   get() = err.ifBlank { out }.ifBlank { "exit $code" }
    }

    fun run(cmd: String): RunResult = try {
        val proc = ProcessBuilder("su", "-c", cmd).redirectErrorStream(false).start()
        val out  = proc.inputStream.bufferedReader().readText().trim()
        val err  = proc.errorStream.bufferedReader().readText().trim()
        RunResult(proc.waitFor(), out, err)
    } catch (e: Exception) {
        RunResult(-1, "", e.message ?: "exception")
    }

    // ── Root availability ─────────────────────────────────────────────────────

    fun isRootAvailable(): Boolean {
        val r = run("id")
        return r.success && r.out.contains("uid=0")
    }

    // ── Block-device discovery ────────────────────────────────────────────────

    private val BLOCK_CANDIDATES = listOf(
        "/dev/block/bootdevice/by-name/cust",
        "/dev/block/by-name/cust",
    )

    fun findBlockDev(): String? {
        for (path in BLOCK_CANDIDATES) {
            if (run("test -b \"$path\" && echo yes").out.contains("yes")) return path
        }
        // Older SoC platform path glob
        val r = run("ls /dev/block/platform/*/by-name/cust 2>/dev/null | head -1")
        return r.out.trim().takeIf { it.isNotEmpty() }
    }

    // ── /proc/mounts helpers ─────────────────────────────────────────────────

    private fun mounts(): List<List<String>> =
        run("cat /proc/mounts").out.lineSequence()
            .map { it.trim().split("\\s+".toRegex()) }
            .filter { it.size >= 4 }
            .toList()

    /**
     * Returns the mount point if cust is already mounted at one of our
     * known locations, and updates [activeMountPoint]. Returns null otherwise.
     */
    fun getExistingMount(): String? {
        val known = setOf(MP_PRIMARY, MP_FALLBACK)
        val found = mounts().firstOrNull { it.getOrNull(1) in known }
            ?.getOrNull(1) ?: return null
        activeMountPoint = found
        return found
    }

    fun getFsType(): String? =
        mounts().firstOrNull { it.getOrNull(1) == activeMountPoint }?.getOrNull(2)

    // ── Mount from block device ───────────────────────────────────────────────

    /**
     * Mounts [blockDev] to the best available mount point.
     *
     * 1. Try /cust  — mkdir may fail silently on a read-only rootfs, but the
     *    directory could still exist from a prior boot → attempt the mount.
     * 2. Fall back to /data/local/tmp/cust_mnt — always writable on Android.
     */
    fun mount(blockDev: String): Pair<Boolean, String> {
        // Attempt 1 — /cust
        run("mkdir -p $MP_PRIMARY 2>/dev/null")
        val r1 = run("mount \"$blockDev\" $MP_PRIMARY 2>&1")
        if (r1.success) { activeMountPoint = MP_PRIMARY; return Pair(true, "") }

        // Attempt 2 — /data/local/tmp/cust_mnt
        val mk = run("mkdir -p $MP_FALLBACK 2>&1")
        if (!mk.success) {
            return Pair(false,
                "mkdir $MP_FALLBACK failed: ${mk.error}\n" +
                "Also tried $MP_PRIMARY: ${r1.error}")
        }
        val r2 = run("mount \"$blockDev\" $MP_FALLBACK 2>&1")
        if (r2.success) { activeMountPoint = MP_FALLBACK; return Pair(true, "") }

        return Pair(false,
            "Tried $MP_PRIMARY: ${r1.error}\n" +
            "Tried $MP_FALLBACK: ${r2.error}")
    }

    // ── Remount rw ────────────────────────────────────────────────────────────

    /**
     * Attempts to remount [activeMountPoint] read-write.
     * On failure, tries restorecon to fix stale SELinux labels then retries.
     */
    fun remountRw(): Pair<Boolean, String> {
        var r = run("mount -o remount,rw \"$activeMountPoint\"")
        if (r.success) return Pair(true, "")
        val firstErr = r.error

        run("restorecon -RF \"$activeMountPoint\"")
        r = run("mount -o remount,rw \"$activeMountPoint\"")
        if (r.success) return Pair(true, "")

        return Pair(false, firstErr)
    }

    // ── Full probe sequence ───────────────────────────────────────────────────

    /**
     * Complete probe: root check → find block dev → mount → check erofs → remount rw.
     * Call from a background thread.
     */
    fun probe(): ProbeResult {
        if (!isRootAvailable()) return ProbeResult.NoRoot

        // Already mounted from a previous tap?
        if (getExistingMount() == null) {
            val dev = findBlockDev() ?: return ProbeResult.NotFound
            val (ok, err) = mount(dev)
            if (!ok) return ProbeResult.MountFailed(err)
        }

        if (getFsType() == "erofs") return ProbeResult.IsErofs(activeMountPoint)

        val (ok, err) = remountRw()
        return if (ok) ProbeResult.OK(activeMountPoint)
        else           ProbeResult.MountFailed(err)
    }
}
