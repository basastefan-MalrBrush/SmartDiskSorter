package com.example.smartdisksorter.core

data class FolderRequest(
    val uid: String,
    val disk: String,
    val candidates: List<String>,
    val splitKey: String? = null,
    val weight: Int = 1
)

object StructureOptimizer {
    fun chooseFolders(
        requests: List<FolderRequest>,
        folderExists: (String, String) -> Boolean,
        minItems: Int = 3,
        maxItems: Int = 400,
        existingCounts: ((String, String) -> Int)? = null
    ): Map<String, String> {
        val support = mutableMapOf<Pair<String, String>, Int>()
        for (req in requests) {
            for (cand in req.candidates) {
                val k = req.disk to cand
                support[k] = (support[k] ?: 0) + req.weight
            }
        }

        val existsCache = mutableMapOf<Pair<String, String>, Boolean>()
        fun exists(disk: String, folder: String): Boolean {
            return existsCache.getOrPut(disk to folder) { folderExists(disk, folder) }
        }

        val chosen = linkedMapOf<String, String>()
        for (req in requests) {
            if (req.candidates.isEmpty()) {
                chosen[req.uid] = "Other"
                continue
            }
            var pick = req.candidates.last()
            for (cand in req.candidates.dropLast(1)) {
                if ((support[req.disk to cand] ?: 0) >= minItems || exists(req.disk, cand)) {
                    pick = cand
                    break
                }
            }
            chosen[req.uid] = pick
        }

        val totals = mutableMapOf<Pair<String, String>, Int>()
        for (req in requests) {
            val k = req.disk to chosen.getValue(req.uid)
            totals[k] = (totals[k] ?: 0) + req.weight
        }
        if (existingCounts != null) {
            for (key in totals.keys.toList()) {
                totals[key] = (totals[key] ?: 0) + existingCounts(key.first, key.second)
            }
        }
        for (req in requests) {
            val folder = chosen.getValue(req.uid)
            val splitKey = req.splitKey
            if (splitKey != null && (totals[req.disk to folder] ?: 0) > maxItems) {
                chosen[req.uid] = "$folder/$splitKey"
            } else if (splitKey != null && exists(req.disk, "$folder/$splitKey")) {
                chosen[req.uid] = "$folder/$splitKey"
            }
        }
        return chosen
    }
}
