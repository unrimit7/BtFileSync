package com.btfilesync.app.security

import java.io.File

data class RootEntry(val id: String, val name: String, val path: String)

class SandboxPathResolver(roots: List<RootEntry>) {
    val roots: List<RootEntry> = roots.map {
        it.copy(path = File(it.path).canonicalPath)
    }

    fun resolveAllowedPath(requestedPath: String): File {
        require(requestedPath.isNotBlank()) { "Path cannot be empty" }
        val normalized = File(requestedPath).canonicalPath
        val allowed = roots.any { root ->
            normalized == root.path || normalized.startsWith(root.path + File.separator)
        }
        if (!allowed) {
            throw SecurityException("Access denied outside shared roots: $requestedPath")
        }
        return File(normalized)
    }

    companion object {
        fun resolveConflictFile(target: File, policy: String): File {
            if (!target.exists()) return target
            return when (policy.lowercase()) {
                "overwrite" -> target
                "skip" -> throw IllegalStateException("File already exists: ${target.name}")
                else -> generateUniqueFile(target)
            }
        }

        fun generateUniqueFile(target: File): File {
            val parent = target.parentFile
            val name = target.name
            val dot = name.lastIndexOf('.')
            val stem = if (dot > 0) name.substring(0, dot) else name
            val ext = if (dot > 0) name.substring(dot) else ""
            var idx = 1
            var candidate: File
            do {
                candidate = File(parent, "$stem ($idx)$ext")
                idx++
            } while (candidate.exists())
            return candidate
        }

        fun validateSingleName(name: String): String {
            val trimmed = name.trim()
            if (trimmed.isBlank() || trimmed.contains('/') || trimmed.contains('\\') || trimmed == "." || trimmed == "..") {
                throw IllegalArgumentException("Invalid name: $name")
            }
            return trimmed
        }
    }
}
