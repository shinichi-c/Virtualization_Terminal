package com.android.virtualization.terminal

import android.content.Intent
import android.os.IBinder
import android.util.Log
import com.topjohnwu.superuser.ipc.RootService
import java.io.File
import java.nio.file.Files

class LxcRootService : RootService() {
    override fun onBind(intent: Intent): IBinder = BinderImpl()

    private class BinderImpl : ILxcRootService.Stub() {
        private fun runProcess(
            cmd: List<String>,
            env: Map<String, String> = emptyMap(),
        ): Pair<Int, String> {
            return try {
                val pb = ProcessBuilder(cmd).redirectErrorStream(true)
                pb.environment().putAll(env)
                val proc = pb.start()
                val out = proc.inputStream.bufferedReader().readText()
                val code = proc.waitFor()
                Log.d(TAG, "cmd=$cmd exit=$code out=${out.take(400)}")
                code to out.trim()
            } catch (e: Exception) {
                Log.e(TAG, "Failed cmd=$cmd", e)
                -1 to (e.message ?: "error")
            }
        }

        private fun lxcEnv(nativeLibDir: String, lxcPath: String): Map<String, String> {
            val filesDir = File(lxcPath).parentFile ?: File("/data/data/com.android.virtualization.terminal/files")
            val runDir = File(filesDir, "run").absolutePath
            File("$runDir/lxc/lock").mkdirs()
            File(filesDir, "usr/lib/lxc/rootfs").mkdirs()
            return mapOf(
                "LD_LIBRARY_PATH" to nativeLibDir,
                "XDG_RUNTIME_DIR" to runDir,
                "TMPDIR" to runDir,
            )
        }

        private fun findTar(): String {
            val candidates = listOf(
                "/system/bin/tar",
                "/data/adb/ksu/bin/busybox",
                "/data/adb/magisk/busybox",
                "/data/adb/ap/bin/busybox",
                "tar",
            )
            return candidates.firstOrNull { File(it).exists() } ?: "tar"
        }

        override fun getState(name: String, lxcPath: String, nativeLibDir: String): String {
            val bin = File(nativeLibDir, "liblxc_info.so").absolutePath
            val (code, out) = runProcess(
                listOf(bin, "-n", name, "-P", lxcPath, "-s", "-H"),
                lxcEnv(nativeLibDir, lxcPath),
            )
            return if (code == 0 && out.isNotEmpty()) out else "STOPPED"
        }

        override fun startContainer(
            name: String,
            lxcPath: String,
            configPath: String,
            logPath: String,
            nativeLibDir: String,
        ): Int {
            File(logPath).parentFile?.mkdirs()
            val bin = File(nativeLibDir, "liblxc_start.so").absolutePath
            return runProcess(
                listOf(bin, "-n", name, "-P", lxcPath, "-f", configPath, "-l", "INFO", "-o", logPath),
                lxcEnv(nativeLibDir, lxcPath),
            ).first
        }

        override fun stopContainer(
            name: String,
            lxcPath: String,
            nativeLibDir: String,
            kill: Boolean,
        ): Int {
            val bin = File(nativeLibDir, "liblxc_stop.so").absolutePath
            val args = mutableListOf(bin, "-n", name, "-P", lxcPath)
            if (kill) args.add("-k")
            return runProcess(args, lxcEnv(nativeLibDir, lxcPath)).first
        }

        override fun extractRootfs(archivePath: String, rootfsDir: String): Int {
            File(rootfsDir).mkdirs()
            val tarTool = findTar()
            val prefix = if (tarTool.endsWith("busybox")) listOf(tarTool, "tar") else listOf(tarTool)
            val xFlag = if (archivePath.endsWith(".gz") || archivePath.endsWith(".tgz")) "-xzpf" else "-xpf"
            var code = runProcess(
                prefix + listOf("--numeric-owner", xFlag, archivePath, "-C", rootfsDir)
            ).first
            if (code != 0) {
                code = runProcess(prefix + listOf(xFlag, archivePath, "-C", rootfsDir)).first
            }
            return code
        }

        override fun removeDir(path: String): Int =
            runProcess(listOf("rm", "-rf", path)).first

        override fun mkdirs(path: String, mode: String): Int {
            return try {
                File(path).mkdirs()
                runProcess(listOf("chmod", mode, path)).first
            } catch (e: Exception) {
                Log.e(TAG, "mkdirs failed: $path", e)
                -1
            }
        }

        override fun writeTextFile(path: String, content: String): Int {
            return try {
                val f = File(path)
                f.parentFile?.mkdirs()
                val p = f.toPath()
                if (Files.isSymbolicLink(p)) {
                    Files.deleteIfExists(p)
                }
                f.writeText(content)
                0
            } catch (e: Exception) {
                Log.e(TAG, "writeTextFile failed: $path", e)
                -1
            }
        }

        override fun execShell(command: String): Int =
            runProcess(listOf("sh", "-c", command)).first

        override fun execArgs(args: Array<String>): Int =
            if (args.isEmpty()) -1 else runProcess(args.toList()).first

        override fun readTextFile(path: String): String {
            return try {
                File(path).readText()
            } catch (_: Exception) {
                ""
            }
        }

        override fun fileExists(path: String): Boolean = File(path).exists()

        override fun getDirSizeBytes(path: String): Long {
            val (code, out) = runProcess(listOf("du", "-sk", path))
            if (code != 0 || out.isEmpty()) return 0L
            val kb = out.lineSequence().firstOrNull()?.trim()?.split(Regex("\\s+"))?.firstOrNull()?.toLongOrNull() ?: 0L
            return kb * 1024L
        }

        override fun bindMount(source: String, target: String): Int {
            val targetDir = File(target)
            if (!targetDir.exists()) {
                targetDir.mkdirs()
            }
            val mounts = readTextFile("/proc/mounts")
            if (mounts.lineSequence().any { it.split(" ").getOrNull(1) == target }) {
                return 0
            }
            val (code, _) = runProcess(listOf("mount", "--bind", source, target))
            if (code != 0) return code
            runProcess(listOf("mount", "--make-rslave", target))
            return 0
        }

        override fun unmountPath(target: String): Int {
            val (code, _) = runProcess(listOf("umount", "-l", target))
            if (code == 0) {
                File(target).delete()
            }
            return code
        }

        override fun attachUsbNode(
            name: String,
            lxcPath: String,
            nativeLibDir: String,
            rootfsDir: String,
            devicePath: String,
        ): Int {
            if (!devicePath.startsWith("/dev/bus/usb/")) return -1
            val lxcDevice = File(nativeLibDir, "liblxc_device.so")
            if (lxcDevice.exists()) {
                val (code, _) = runProcess(
                    listOf(lxcDevice.absolutePath, "-n", name, "-P", lxcPath, "add", devicePath),
                    lxcEnv(nativeLibDir, lxcPath),
                )
                if (code == 0) {
                    runProcess(listOf("chmod", "0666", "$rootfsDir$devicePath"))
                    return 0
                }
            }
            val (statCode, statOut) = runProcess(listOf("stat", "-c", "%t:%T", devicePath))
            if (statCode != 0 || !statOut.contains(":")) return -1
            val parts = statOut.split(":")
            val major = parts[0].trim().toIntOrNull(16) ?: return -1
            val minor = parts[1].trim().toIntOrNull(16) ?: return -1
            val dst = File("$rootfsDir$devicePath")
            dst.parentFile?.mkdirs()
            dst.delete()
            val (mkCode, _) = runProcess(listOf("mknod", "-m", "0666", dst.absolutePath, "c", major.toString(), minor.toString()))
            return mkCode
        }

        override fun detachUsbNode(
            name: String,
            lxcPath: String,
            rootfsDir: String,
            devicePath: String,
        ): Int {
            if (!devicePath.startsWith("/dev/bus/usb/")) return -1
            return try {
                val dst = File("$rootfsDir$devicePath")
                if (dst.exists()) dst.delete()
                0
            } catch (_: Exception) {
                -1
            }
        }

        companion object {
            private const val TAG = "LxcRootService"
        }
    }
}
