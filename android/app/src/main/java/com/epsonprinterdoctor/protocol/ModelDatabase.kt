package com.epsonprinterdoctor.protocol

import android.content.Context
import org.json.JSONObject

data class WasteDef(
    val oids: List<Int>,
    val divider: Double
)

data class FatalLogSlot(
    val name: String,
    val kind: String,
    val registers: List<Int>
)

data class MaintenanceOpDef(
    val name: String,
    val type: String, // "service", "classic", "startcl", "startff"
    val data: ByteArray
) {
    override fun equals(other: Any?): Boolean =
        other is MaintenanceOpDef && name == other.name && type == other.type && data.contentEquals(other.data)
    override fun hashCode(): Int = 31 * (31 * name.hashCode() + type.hashCode()) + data.contentHashCode()
}

data class FatalCatalogEntry(
    val kind: String,
    val code: String,
    val description: String
)

data class PrinterModelConfig(
    val name: String,
    val readKey: IntArray,
    val writeKey: ByteArray?,
    val aliases: List<String>,
    val aliasOf: String?,
    val idProduct: Int?,
    val serialNumberGroups: List<List<Int>>,
    val printerHeadIdH: List<Int> = emptyList(),
    val printerHeadIdF: List<Int> = emptyList(),
    val wifiMacAddress: List<Int> = emptyList(),
    val brandNameOids: List<Int> = emptyList(),
    val modelNameOids: List<Int> = emptyList(),
    val inkReplacementCounters: Map<String, Map<String, Int>> = emptyMap(),
    val waste: Map<String, WasteDef>,
    val rawWasteReset: Map<Int, Int>,
    val wasteResetCommit: Map<Int, Int>,
    val stats: Map<String, List<Int>>,
    val fatalLog: List<FatalLogSlot>,
    val lastPrinterFatalErrors: List<Int>,
    val cleanings: List<MaintenanceOpDef> = emptyList(),
    val chargings: List<MaintenanceOpDef> = emptyList(),
    val fatalProfileId: String? = null
) {
    val canWriteEeprom: Boolean
        get() = writeKey != null && writeKey.isNotEmpty()

    val canResetWaste: Boolean
        get() = canWriteEeprom && (rawWasteReset.isNotEmpty() || waste.containsKey("main_waste"))
}

/**
 * Loads printer model definitions from `assets/models.json`, per-model & global fatal code
 * tables from `assets/fatal_codes_db.json`, and user overrides from `assets/fatal_codes.json`.
 */
class ModelDatabase(
    val models: Map<String, PrinterModelConfig>,
    val fatalCodeMeanings: Map<String, String>,
    val fatalProfiles: Map<String, Map<String, Map<String, String>>> = emptyMap(),
    val fatalCatalog: List<FatalCatalogEntry> = emptyList()
) {
    val sortedModelNames: List<String> = models.keys.sorted()

    private val catalogByKind: Map<String, Map<String, String>> = buildMap {
        for (entry in fatalCatalog) {
            val map = getOrPut(entry.kind.lowercase()) { linkedMapOf() } as MutableMap<String, String>
            map.putIfAbsent(normalizeCode(entry.code), entry.description)
        }
    }

    private val upperLookup: Map<String, String> = buildMap {
        for ((name, cfg) in models) {
            put(name.uppercase(), name)
            for (alias in cfg.aliases) {
                putIfAbsent(alias.uppercase(), alias)
            }
        }
    }

    fun get(modelName: String): PrinterModelConfig? {
        models[modelName]?.let { return it }
        val canonical = upperLookup[modelName.trim().uppercase()] ?: return null
        return models[canonical]
    }

    fun canonicalModel(rawName: String?): String? {
        if (rawName.isNullOrBlank()) return null
        val trimmed = rawName.trim()
        upperLookup[trimmed.uppercase()]?.let { return it }

        val tokens = MODEL_TOKEN_REGEX.findAll(trimmed.uppercase()).map { it.value }.toList()
        for (token in tokens) {
            upperLookup[token]?.let { return it }
        }
        return null
    }

    fun findByUsbProductId(productId: Int): String? {
        return models.values.firstOrNull { it.idProduct == productId && it.aliasOf == null }?.name
            ?: models.values.firstOrNull { it.idProduct == productId }?.name
    }

    fun search(query: String): List<PrinterModelConfig> {
        val q = query.trim().uppercase()
        if (q.isEmpty()) return sortedModelNames.mapNotNull { models[it] }
        return sortedModelNames.mapNotNull { models[it] }.filter { cfg ->
            cfg.name.uppercase().contains(q) ||
                cfg.aliases.any { it.uppercase().contains(q) } ||
                (cfg.aliasOf?.uppercase()?.contains(q) == true)
        }
    }

    /**
     * Resolve a fatal error hex code to its human-readable service-manual description.
     *
     * Priority:
     *  1. User overrides in `fatal_codes.json`
     *  2. Selected model's exact profile from `devices.xml` matching `kind` (printer/scanner/general)
     *  3. Selected model's profile (any kind)
     *  4. Global Epson catalog matching `kind`
     *  5. Global Epson catalog (any kind)
     *
     * Handles both padded (`0x0002`) and compact (`0x02`) hex spellings automatically.
     */
    fun lookupFatalMeaning(config: PrinterModelConfig?, kind: String, hexCode: String): String? {
        val candidates = codeVariants(hexCode)
        val kindKey = kind.lowercase()

        // 1. User overrides
        for (c in candidates) {
            fatalCodeMeanings[c]?.let { return it }
        }

        // 2 & 3. Model-specific profile from devices.xml
        val profile = config?.fatalProfileId?.let { fatalProfiles[it] }
        if (profile != null) {
            val kindMap = profile[kindKey]
            if (kindMap != null) {
                for (c in candidates) kindMap[c]?.let { return it }
            }
            for ((_, m) in profile) {
                for (c in candidates) m[c]?.let { return it }
            }
        }

        // 4 & 5. Global Epson fatal catalog
        catalogByKind[kindKey]?.let { kindMap ->
            for (c in candidates) kindMap[c]?.let { return it }
        }
        for ((_, m) in catalogByKind) {
            for (c in candidates) m[c]?.let { return it }
        }
        return null
    }

    /**
     * Offline search across all 458+ Epson fatal error codes by hex code or keyword.
     */
    fun searchFatalCatalog(query: String, kindFilter: String? = null): List<FatalCatalogEntry> {
        val q = query.trim().lowercase()
        val qNoPrefix = q.removePrefix("0x")
        return fatalCatalog.filter { entry ->
            if (kindFilter != null && !entry.kind.equals(kindFilter, ignoreCase = true)) {
                return@filter false
            }
            if (q.isEmpty()) return@filter true
            entry.code.lowercase().contains(q) ||
                entry.code.lowercase().removePrefix("0x").contains(qNoPrefix) ||
                entry.description.lowercase().contains(q) ||
                entry.kind.lowercase().contains(q)
        }
    }

    companion object {
        private val MODEL_TOKEN_REGEX = Regex("[A-Z]{1,3}-?\\d{3,5}[A-Z]?")

        fun normalizeCode(raw: String): String {
            val s = raw.trim().uppercase()
            return if (s.startsWith("0X")) "0x" + s.substring(2) else "0x$s"
        }

        private fun codeVariants(hexCode: String): List<String> {
            val norm = normalizeCode(hexCode)
            val hexPart = norm.removePrefix("0x")
            val num = hexPart.toLongOrNull(16) ?: return listOf(norm)
            return linkedSetOf(
                norm,
                "0x%02X".format(num),
                "0x%04X".format(num),
                "0x%06X".format(num),
                "0x%X".format(num)
            ).toList()
        }

        fun loadFromAssets(context: Context): ModelDatabase {
            val modelsJson = context.assets.open("models.json").bufferedReader().use { it.readText() }
            val fatalJson = try {
                context.assets.open("fatal_codes.json").bufferedReader().use { it.readText() }
            } catch (_: Exception) {
                "{}"
            }
            val fatalDbJson = try {
                context.assets.open("fatal_codes_db.json").bufferedReader().use { it.readText() }
            } catch (_: Exception) {
                null
            }
            return parse(modelsJson, fatalJson, fatalDbJson)
        }

        fun parse(
            modelsJsonText: String,
            fatalCodesJsonText: String = "{}",
            fatalDbJsonText: String? = null
        ): ModelDatabase {
            val root = JSONObject(modelsJsonText)
            val modelsObj = root.getJSONObject("models")
            val models = linkedMapOf<String, PrinterModelConfig>()

            fun readIntList(obj: JSONObject, key: String): List<Int> {
                if (!obj.has(key) || obj.isNull(key)) return emptyList()
                val arr = obj.getJSONArray(key)
                return List(arr.length()) { arr.getInt(it) }
            }

            fun readMaintenanceOps(obj: JSONObject, key: String): List<MaintenanceOpDef> {
                if (!obj.has(key) || obj.isNull(key)) return emptyList()
                val arr = obj.getJSONArray(key)
                return List(arr.length()) { i ->
                    val item = arr.getJSONObject(i)
                    val dArr = item.getJSONArray("data")
                    val bytes = ByteArray(dArr.length()) { idx -> (dArr.getInt(idx) and 0xFF).toByte() }
                    MaintenanceOpDef(
                        name = item.getString("name"),
                        type = item.optString("type", "service"),
                        data = bytes
                    )
                }
            }

            val keys = modelsObj.keys()
            while (keys.hasNext()) {
                val name = keys.next()
                val obj = modelsObj.getJSONObject(name)

                val rkArr = obj.getJSONArray("read_key")
                val readKey = IntArray(rkArr.length()) { rkArr.getInt(it) }

                val writeKey = if (obj.has("write_key") && !obj.isNull("write_key")) {
                    val wkArr = obj.getJSONArray("write_key")
                    ByteArray(wkArr.length()) { (wkArr.getInt(it) and 0xFF).toByte() }
                } else null

                val aliases = if (obj.has("aliases")) {
                    val arr = obj.getJSONArray("aliases")
                    List(arr.length()) { arr.getString(it) }
                } else emptyList()

                val aliasOf = if (obj.has("alias_of") && !obj.isNull("alias_of")) {
                    obj.getString("alias_of")
                } else null

                val idProduct = if (obj.has("id_product") && !obj.isNull("id_product")) {
                    obj.getInt("id_product")
                } else null

                val serialGroups = if (obj.has("serial_number")) {
                    val outer = obj.getJSONArray("serial_number")
                    List(outer.length()) { gi ->
                        val inner = outer.getJSONArray(gi)
                        List(inner.length()) { idx -> inner.getInt(idx) }
                    }
                } else emptyList()

                val inkRep = linkedMapOf<String, Map<String, Int>>()
                if (obj.has("ink_replacement_counters") && !obj.isNull("ink_replacement_counters")) {
                    val irObj = obj.getJSONObject("ink_replacement_counters")
                    val cKeys = irObj.keys()
                    while (cKeys.hasNext()) {
                        val color = cKeys.next()
                        val sub = irObj.getJSONObject(color)
                        val subMap = linkedMapOf<String, Int>()
                        val sKeys = sub.keys()
                        while (sKeys.hasNext()) {
                            val sk = sKeys.next()
                            subMap[sk] = sub.getInt(sk)
                        }
                        inkRep[color] = subMap
                    }
                }

                val waste = linkedMapOf<String, WasteDef>()
                if (obj.has("waste")) {
                    val wObj = obj.getJSONObject("waste")
                    val wKeys = wObj.keys()
                    while (wKeys.hasNext()) {
                        val wk = wKeys.next()
                        val def = wObj.getJSONObject(wk)
                        val oidsArr = def.getJSONArray("oids")
                        val oids = List(oidsArr.length()) { oidsArr.getInt(it) }
                        waste[wk] = WasteDef(oids, def.getDouble("divider"))
                    }
                }

                val rawWasteReset = linkedMapOf<Int, Int>()
                if (obj.has("raw_waste_reset")) {
                    val rObj = obj.getJSONObject("raw_waste_reset")
                    val rKeys = rObj.keys()
                    while (rKeys.hasNext()) {
                        val rk = rKeys.next()
                        rawWasteReset[rk.toInt()] = rObj.getInt(rk)
                    }
                }

                val wasteResetCommit = linkedMapOf<Int, Int>()
                if (obj.has("waste_reset_commit")) {
                    val cObj = obj.getJSONObject("waste_reset_commit")
                    val cKeys = cObj.keys()
                    while (cKeys.hasNext()) {
                        val ck = cKeys.next()
                        wasteResetCommit[ck.toInt()] = cObj.getInt(ck)
                    }
                }

                val stats = linkedMapOf<String, List<Int>>()
                if (obj.has("stats")) {
                    val sObj = obj.getJSONObject("stats")
                    val sKeys = sObj.keys()
                    while (sKeys.hasNext()) {
                        val sk = sKeys.next()
                        val arr = sObj.getJSONArray(sk)
                        stats[sk] = List(arr.length()) { arr.getInt(it) }
                    }
                }

                val fatalLog = mutableListOf<FatalLogSlot>()
                if (obj.has("fatal_log")) {
                    val fArr = obj.getJSONArray("fatal_log")
                    for (i in 0 until fArr.length()) {
                        val g = fArr.getJSONObject(i)
                        val regsArr = g.getJSONArray("registers")
                        val regs = List(regsArr.length()) { regsArr.getInt(it) }
                        fatalLog.add(
                            FatalLogSlot(
                                name = g.getString("name"),
                                kind = g.optString("kind", "printer"),
                                registers = regs
                            )
                        )
                    }
                }

                val lastFatals = readIntList(obj, "last_printer_fatal_errors")
                val fatalProfileId = if (obj.has("fatal_profile") && !obj.isNull("fatal_profile")) {
                    obj.getString("fatal_profile")
                } else null

                models[name] = PrinterModelConfig(
                    name = name,
                    readKey = readKey,
                    writeKey = writeKey,
                    aliases = aliases,
                    aliasOf = aliasOf,
                    idProduct = idProduct,
                    serialNumberGroups = serialGroups,
                    printerHeadIdH = readIntList(obj, "printer_head_id_h"),
                    printerHeadIdF = readIntList(obj, "printer_head_id_f"),
                    wifiMacAddress = readIntList(obj, "wifi_mac_address"),
                    brandNameOids = readIntList(obj, "brand_name"),
                    modelNameOids = readIntList(obj, "model_name"),
                    inkReplacementCounters = inkRep,
                    waste = waste,
                    rawWasteReset = rawWasteReset,
                    wasteResetCommit = wasteResetCommit,
                    stats = stats,
                    fatalLog = fatalLog,
                    lastPrinterFatalErrors = lastFatals,
                    cleanings = readMaintenanceOps(obj, "cleanings"),
                    chargings = readMaintenanceOps(obj, "chargings"),
                    fatalProfileId = fatalProfileId
                )
            }

            val fatalMeanings = linkedMapOf<String, String>()
            val fRoot = JSONObject(fatalCodesJsonText)
            val fKeys = fRoot.keys()
            while (fKeys.hasNext()) {
                val k = fKeys.next()
                if (!k.startsWith("_")) {
                    fatalMeanings[normalizeCode(k)] = fRoot.getString(k)
                }
            }

            val fatalProfiles = linkedMapOf<String, Map<String, Map<String, String>>>()
            val catalog = mutableListOf<FatalCatalogEntry>()
            if (!fatalDbJsonText.isNullOrBlank()) {
                val dbRoot = JSONObject(fatalDbJsonText)
                if (dbRoot.has("profiles")) {
                    val pObj = dbRoot.getJSONObject("profiles")
                    val pKeys = pObj.keys()
                    while (pKeys.hasNext()) {
                        val pid = pKeys.next()
                        val kindObj = pObj.getJSONObject(pid)
                        val kindMap = linkedMapOf<String, Map<String, String>>()
                        val kKeys = kindObj.keys()
                        while (kKeys.hasNext()) {
                            val kind = kKeys.next()
                            val codesObj = kindObj.getJSONObject(kind)
                            val codeMap = linkedMapOf<String, String>()
                            val cKeys = codesObj.keys()
                            while (cKeys.hasNext()) {
                                val code = cKeys.next()
                                codeMap[normalizeCode(code)] = codesObj.getString(code)
                            }
                            kindMap[kind.lowercase()] = codeMap
                        }
                        fatalProfiles[pid] = kindMap
                    }
                }
                if (dbRoot.has("catalog")) {
                    val catObj = dbRoot.getJSONObject("catalog")
                    val kKeys = catObj.keys()
                    while (kKeys.hasNext()) {
                        val kind = kKeys.next()
                        val codesObj = catObj.getJSONObject(kind)
                        val cKeys = codesObj.keys()
                        while (cKeys.hasNext()) {
                            val code = cKeys.next()
                            catalog.add(
                                FatalCatalogEntry(
                                    kind = kind.uppercase(),
                                    code = normalizeCode(code),
                                    description = codesObj.getString(code)
                                )
                            )
                        }
                    }
                    catalog.sortWith(compareBy<FatalCatalogEntry> { it.kind }.thenBy { it.code })
                }
            }

            return ModelDatabase(models, fatalMeanings, fatalProfiles, catalog)
        }
    }
}
