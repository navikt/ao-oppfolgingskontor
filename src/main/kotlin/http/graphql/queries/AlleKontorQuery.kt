package no.nav.http.graphql.queries

import com.expediagroup.graphql.server.operations.Query
import no.nav.db.entity.ArbeidsOppfolgingKontorEntity
import no.nav.db.entity.GeografiskTilknyttetKontorEntity
import no.nav.db.table.ArbeidsOppfolgingKontorTable
import no.nav.db.table.GeografiskTilknytningKontorTable
import no.nav.http.client.NorgKontorType
import no.nav.http.client.MinimaltNorgKontor
import no.nav.http.client.Norg2Client
import no.nav.http.graphql.schemas.AlleKontorQueryDto
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.core.eq
import org.slf4j.LoggerFactory

val velgbareNorgKontorTyper = listOf(
    NorgKontorType.LOKAL,
)

fun erValgbartKontor(kontor: MinimaltNorgKontor): Boolean {
    if (kontor.type in velgbareNorgKontorTyper) return true
    if (kontor.erEgenAnsattKontor()) return true
    return false
}

fun erAvvikletKontor(kontor: AlleKontorQueryDto): Boolean =
    kontor.kontorNavn.trimStart().startsWith("avviklet", ignoreCase = true)

class AlleKontorQuery(
    val norg2Client: Norg2Client
): Query {
    val logger = LoggerFactory.getLogger(AlleKontorQuery::class.java)

    suspend fun alleKontor(ident: String? = null, kunEnheterForEgneAnsatte: Boolean? = null): List<AlleKontorQueryDto> {
        return runCatching {
            if (kunEnheterForEgneAnsatte == true) {
                return@runCatching norg2Client.hentEnheterForEgneAnsatte()
                    .map { AlleKontorQueryDto(it.kontorId, it.navn) }
                    .sortedBy { it.kontorId.toLong() }
            }

            val gtKontor = transaction {
                GeografiskTilknyttetKontorEntity.find { GeografiskTilknytningKontorTable.id eq ident }.firstOrNull()
            }
            val aoKontor = transaction {
                ArbeidsOppfolgingKontorEntity.find { ArbeidsOppfolgingKontorTable.id eq ident }.firstOrNull()
            }
            val skalSortereGtKontorFørst = gtKontor != null && (aoKontor == null || aoKontor.kontorId != gtKontor.kontorId)

            val spesialKontorerSomSkalSorteresFørst = listOf(
                AlleKontorQueryDto("4154","Nasjonal oppfølgingsenhet"),
                AlleKontorQueryDto("0393","Nav utland og fellestjenester Oslo"))

            val andreSpesialKontorer = listOf(
                AlleKontorQueryDto("2103","Nav Vikafossen"),
                AlleKontorQueryDto("2990","Nav IT-avdelingen"),
                // https://jira.adeo.no/browse/FAGSYSTEM-446361
                AlleKontorQueryDto("0691","Nav arbeidslivssenter Vest-Viken")
            )

            val sykefraværskontorer = listOf(
                AlleKontorQueryDto("1476","Nav sjukefråværsavdeling region Sunnfjord"),
                AlleKontorQueryDto("0391","Arbeidslivssenter Oslo"),
                AlleKontorQueryDto("0491","Arbeidslivssenter Innlandet"),
                AlleKontorQueryDto("0676","ROE Regional oppfølgingsenhet Vest-Viken"),
            )

            val lokalKontorer = norg2Client.hentAlleEnheter()
                .filter { erValgbartKontor(it) }
                .filterNot { it.nedlagt }
                .map { AlleKontorQueryDto(it.kontorId,it.navn) }
                .filterNot { erAvvikletKontor(it) }

            val gtKontorDto = lokalKontorer
                .firstOrNull { it.kontorId == gtKontor?.kontorId }
                ?.takeIf { skalSortereGtKontorFørst }

            val kontorerSortertPåEnhetId = (lokalKontorer + andreSpesialKontorer + sykefraværskontorer)
                .filterNot { it.kontorId == gtKontorDto?.kontorId }
                .sortedBy { it.kontorId.toLong() }

            buildList {
                gtKontorDto?.let { add(it) }
                addAll(spesialKontorerSomSkalSorteresFørst)
                addAll(kontorerSortertPåEnhetId)
            }

        }
            .onSuccess { it }
            .onFailure {
                logger.error("Kunne ikke hente liste over kontor: ${it.cause} ${it.message}", it)
                throw it
            }
            .getOrThrow()
    }
}
