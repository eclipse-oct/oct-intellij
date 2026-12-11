package org.typefox.oct.fileSystem

import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile

/** Host-side mapping between protocol paths and local files, for a fixed set of shared roots. */
class SharedRootsPathMapper(val roots: Map<String, VirtualFile>) : SessionPathMapper {

    override fun toVirtualFile(protocolPath: String): VirtualFile? {
        val slashIndex = protocolPath.indexOf('/')
        val rootName = if (slashIndex < 0) protocolPath else protocolPath.substring(0, slashIndex)
        val rest = if (slashIndex < 0) "" else protocolPath.substring(slashIndex + 1)

        val root = roots[rootName] ?: return null
        val file = if (rest.isEmpty()) root else (root.findFileByRelativePath(rest) ?: return null)

        // Guards against path traversal escaping the shared root (e.g. "root/../../etc/passwd").
        return if (VfsUtilCore.isAncestor(root, file, false)) file else null
    }

    override fun toProtocolPath(file: VirtualFile): String? {
        for ((name, root) in roots) {
            if (VfsUtilCore.isAncestor(root, file, false)) {
                val rel = VfsUtilCore.getRelativePath(file, root)
                return if (rel.isNullOrEmpty()) name else "$name/$rel"
            }
        }
        return null
    }

    /** String-based variant used by [OCTFileListener], which only has a raw path, not a (possibly already-deleted) VirtualFile. */
    fun toProtocolPath(absolutePath: String): String? {
        val normalized = absolutePath.replace("\\", "/")
        for ((name, root) in roots) {
            val rootPath = root.path
            if (normalized == rootPath) return name
            if (normalized.startsWith("$rootPath/")) return "$name/${normalized.substring(rootPath.length + 1)}"
        }
        return null
    }
}
