package app.canabicultarr.engine

import kotlin.uuid.Uuid
import kotlinx.serialization.Serializable

@Serializable
class DirectoryEntry(
    override val id: String, override val name: String, val facts: List<PlantFact>,
) : NamedChoice

@Serializable
internal class DirectoryPage(val strains: List<CatalogStrain>, val locations: List<CatalogLocation>)

@Serializable
internal class CatalogStrain(
    val id: String, val name: String, val classification: String? = null,
    val triploid: Boolean = false, val f1: Boolean = false, val seedType: String? = null,
    val thc: String? = null, val cbd: String? = null, val lineage: String? = null, val yieldPerM2: String? = null,
) {
    fun entry(): DirectoryEntry {
        checkEntry(id, name, 120)
        if (thc?.validName() != thc || cbd?.validName() != cbd || lineage?.validName(2000) != lineage ||
            yieldPerM2?.matches(yieldPattern) == false
        ) throw SyncFailure(502)
        return DirectoryEntry(id, name, buildList {
            add(PlantFact("catalogReference", "#" + id.take(8)))
            addTraits(classification, triploid, f1, seedType)
            thc?.let { add(PlantFact("catalogTHC", it)) }
            cbd?.let { add(PlantFact("catalogCBD", it)) }
            yieldPerM2?.let { add(PlantFact("catalogYield", it)) }
            lineage?.let { add(PlantFact("catalogParents", it)) }
        })
    }
}

@Serializable
internal class CatalogLocation(val id: String, val name: String, val type: String, val code: String? = null) {
    fun entry(): DirectoryEntry {
        checkEntry(id, name, 512)
        val kind = when (type) {
            "site" -> "journalSite"
            "room" -> "catalogRoom"
            "zone" -> "catalogZone"
            else -> throw SyncFailure(502)
        }
        if (code?.validName(32) != code) throw SyncFailure(502)
        return DirectoryEntry(id, name, buildList {
            add(PlantFact("catalogKind", terms = listOf(kind)))
            add(PlantFact("catalogReference", code ?: "#" + id.take(8)))
        })
    }
}

private val yieldPattern = Regex("""[0-9]{1,8}(?:[.][0-9]{1,2})?""")

private fun checkEntry(id: String, name: String, limit: Int) {
    if (Uuid.parseOrNull(id)?.toString() != id || name.validName(limit) != name) throw SyncFailure(502)
}
