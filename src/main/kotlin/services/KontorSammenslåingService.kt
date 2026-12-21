package services

import no.nav.NavAnsatt
import no.nav.db.Ident
import no.nav.db.IdentSomKanLagres
import no.nav.db.table.ArbeidsOppfolgingKontorTable
import no.nav.domain.KontorId
import no.nav.domain.KontorTilordning
import no.nav.domain.OppfolgingsperiodeId
import no.nav.domain.Veileder
import no.nav.domain.events.KontorEndretPgaAdminKontorSammenslåing
import no.nav.services.TilordneKontor
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

class `KontorSammenslåingService`(
    val tilordneKontor: TilordneKontor,
    val kontorRepubliseringService: KontorRepubliseringService
) {

    suspend fun slåSammenKontorer(navAnsatt: NavAnsatt, kontorer: KontorSammenSlåing) {
        prosesserAlleBrukereIBatch(navAnsatt, kontorer)
    }

    private tailrec suspend fun prosesserAlleBrukereIBatch(navAnsatt: NavAnsatt, kontorSammenSlåing: KontorSammenSlåing) {
        // Sikre at alle endringer skjer samtidig
        val perioderSomSkalRepubliseres = suspendTransaction {
            val batchMedBrukereSomHvorKontorSkalMigreres = hentKontorBatch(kontorSammenSlåing.fraKontorer, 2000)
            if (batchMedBrukereSomHvorKontorSkalMigreres.isEmpty()) return@suspendTransaction null
            // For hver entry, sett kontoret
            // Alle kontor-endringer må ha en tilsvarende kontor-historikk entry i samme transaksjon som selve endringen i kontoret
            batchMedBrukereSomHvorKontorSkalMigreres
                .map {
                    tilordneKontorForBruker(Veileder(navAnsatt.navIdent), it, kontorSammenSlåing.tilKontor)
                    it.second
                }
        }

        if (perioderSomSkalRepubliseres == null) return

        kontorRepubliseringService.republiserKontorer(perioderSomSkalRepubliseres)
        prosesserAlleBrukereIBatch(navAnsatt, kontorSammenSlåing)
    }

    fun antallKontorerSomSkalEndres(fraKontorer: List<KontorId>): Long = transaction {
        ArbeidsOppfolgingKontorTable
            .selectAll()
            .where { ArbeidsOppfolgingKontorTable.kontorId inList fraKontorer.map { it.id } }
            .count()
    }

    private fun hentKontorBatch(fraKontorer: List<KontorId>, batchSize: Int): List<Pair<IdentSomKanLagres, OppfolgingsperiodeId>> {
        return ArbeidsOppfolgingKontorTable
            .select(ArbeidsOppfolgingKontorTable.oppfolgingsperiodeId, ArbeidsOppfolgingKontorTable.id)
            .where { ArbeidsOppfolgingKontorTable.kontorId inList fraKontorer.map { it.id } }
            .limit(batchSize)
            .mapNotNull {
                val ident = Ident.validateOrThrow(it[ArbeidsOppfolgingKontorTable.id].value, Ident.HistoriskStatus.UKJENT)
                val oppfolgingsperiode = OppfolgingsperiodeId(it[ArbeidsOppfolgingKontorTable.oppfolgingsperiodeId])
                if (ident !is IdentSomKanLagres) return@mapNotNull null
                ident to oppfolgingsperiode
            }
    }

    private fun tilordneKontorForBruker(veileder: Veileder, bruker: Pair<IdentSomKanLagres, OppfolgingsperiodeId>, kontorId: KontorId) {
        tilordneKontor(KontorEndretPgaAdminKontorSammenslåing(
            tilordning = KontorTilordning(
                bruker.first,
                kontorId,
                bruker.second,
            ),
            adminBruker = veileder
        ))
    }
}

data class KontorSammenSlåing(
    val fraKontorer: List<KontorId>,
    val tilKontor: KontorId
)

