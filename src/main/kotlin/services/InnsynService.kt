package services

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import no.nav.db.Ident
import org.intellij.lang.annotations.Language
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import javax.sql.DataSource

@Serializable
data class TabellUttrekk(
    val navn: String,
    val kolonner: List<String>,
    val rader: List<List<JsonElement>>,
)

@Serializable
data class BrukerdataUttrekk(
    val ident: String,
    val tabeller: List<TabellUttrekk>,
)

private enum class InnsynTabell(
    val tabellnavn: String,
    @Language("PostgreSQL") val sql: String,
) {
    IDENT_MAPPING("ident_mapping", "select * from ident_mapping where intern_ident = ?"),
    ARBEIDSOPPFOLGINGSKONTOR("arbeidsoppfolgingskontor", "select * from arbeidsoppfolgingskontor where fnr = any(?)"),
    ARENAKONTOR("arenakontor", "select * from arenakontor where fnr = any(?)"),
    GEOGRAFISKTILKNYTNINGKONTOR("geografisktilknytningkontor", "select * from geografisktilknytningkontor where fnr = any(?)"),
    KONTORHISTORIKK("kontorhistorikk", "select * from kontorhistorikk where ident = any(?)"),
}

class InnsynService(
    private val datasource: DataSource,
) {
    fun hentBrukerdata(ident: Ident, internIdent: Long): BrukerdataUttrekk {
        return datasource.connection.use { connection ->
            connection.isReadOnly = true
            val identMapping = connection.hentTabell(InnsynTabell.IDENT_MAPPING) { setLong(1, internIdent) }
            val identer = identMapping.verdierIKolonne("ident")
            val identArray = connection.createArrayOf("text", identer.toTypedArray())

            val tabeller = (InnsynTabell.entries - InnsynTabell.IDENT_MAPPING).map { tabell ->
                connection.hentTabell(tabell) { setArray(1, identArray) }
            }

            BrukerdataUttrekk(
                ident = ident.value,
                tabeller = tabeller + identMapping,
            )
        }
    }

    private fun Connection.hentTabell(
        tabell: InnsynTabell,
        settParametre: PreparedStatement.() -> Unit,
    ): TabellUttrekk {
        return prepareStatement(tabell.sql).use { statement ->
            statement.settParametre()
            statement.executeQuery().use { rs -> rs.tilTabellUttrekk(tabell.tabellnavn) }
        }
    }
}

private fun TabellUttrekk.verdierIKolonne(kolonne: String): List<String> {
    val index = kolonner.indexOf(kolonne)
    require(index >= 0) { "Fant ikke kolonne '$kolonne' i tabell '$navn'" }
    return rader.mapNotNull { rad -> (rad[index] as? JsonPrimitive)?.contentOrNull }
}

private fun ResultSet.tilTabellUttrekk(tabell: String): TabellUttrekk {
    val antallKolonner = metaData.columnCount
    val kolonner = (1..antallKolonner).map { metaData.getColumnLabel(it) }
    val rader = generateSequence {
        if (next()) (1..antallKolonner).map { kolonneVerdi(it) } else null
    }.toList()
    return TabellUttrekk(navn = tabell, kolonner = kolonner, rader = rader)
}

private fun ResultSet.kolonneVerdi(index: Int): JsonElement {
    val verdi = when (metaData.getColumnTypeName(index)) {
        "timestamptz" -> getObject(index, OffsetDateTime::class.java)
        "timestamp" -> getObject(index, LocalDateTime::class.java)
        "date" -> getObject(index, LocalDate::class.java)
        "bpchar" -> getString(index)?.trim()
        else -> getObject(index)
    }
    return when (verdi) {
        null -> JsonNull
        is Boolean -> JsonPrimitive(verdi)
        is Number -> JsonPrimitive(verdi)
        else -> JsonPrimitive(verdi.toString())
    }
}
