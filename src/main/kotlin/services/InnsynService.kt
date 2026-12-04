package services

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import no.nav.db.Ident
import org.intellij.lang.annotations.Language
import java.sql.Connection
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

private data class TabellKilde(val tabell: String, val identKolonne: String)

class InnsynService(
    private val datasource: DataSource,
) {
    private val tabellerMedIdent = listOf(
        TabellKilde("oppfolgingsperiode", "fnr"),
        TabellKilde("arbeidsoppfolgingskontor", "fnr"),
        TabellKilde("arenakontor", "fnr"),
        TabellKilde("geografisktilknytningkontor", "fnr"),
        TabellKilde("kontorhistorikk", "ident"),
    )

    fun hentBrukerdata(ident: Ident, internIdent: Long): BrukerdataUttrekk {
        return datasource.connection.use { connection ->
            connection.isReadOnly = true
            val identMapping = connection.hentTabell("ident_mapping", "intern_ident = ?") { setLong(1, internIdent) }
            val identer = identMapping.verdierIKolonne("ident")

            val tabeller = tabellerMedIdent.map { kilde ->
                connection.hentTabell(kilde.tabell, "${kilde.identKolonne} = any(?)") {
                    setArray(1, connection.createArrayOf("text", identer.toTypedArray()))
                }
            }

            BrukerdataUttrekk(
                ident = ident.value,
                tabeller = tabeller + identMapping,
            )
        }
    }

    private fun Connection.hentTabell(
        tabell: String,
        where: String,
        settParametre: java.sql.PreparedStatement.() -> Unit,
    ): TabellUttrekk {
        @Language("PostgreSQL")
        val query = "select * from $tabell where $where"
        return prepareStatement(query).use { statement ->
            statement.settParametre()
            statement.executeQuery().use { rs -> rs.tilTabellUttrekk(tabell) }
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
