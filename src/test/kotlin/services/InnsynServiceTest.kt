package services

import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.JsonPrimitive
import no.nav.db.Ident
import no.nav.domain.KontorId
import no.nav.utils.TestDb
import no.nav.utils.flywayMigrationInTest
import no.nav.utils.gittBrukerUnderOppfolging
import no.nav.utils.gittIdentIMapping
import no.nav.utils.gittIdentMedKontor
import no.nav.utils.randomAktorId
import no.nav.utils.randomFnr
import no.nav.utils.randomInternIdent
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test

class InnsynServiceTest {
    private val service = InnsynService(TestDb.postgres)

    companion object {
        @BeforeAll
        @JvmStatic
        fun setup() {
            flywayMigrationInTest()
        }
    }

    @Test
    fun `Skal hente rader for alle identer knyttet til samme intern ident`() {
        val fnr = randomFnr()
        val historiskFnr = randomFnr(Ident.HistoriskStatus.HISTORISK)
        val aktorId = randomAktorId()
        val internIdent = randomInternIdent()
        gittIdentIMapping(listOf(fnr, historiskFnr, aktorId), internId = internIdent)
        val periode = gittBrukerUnderOppfolging(historiskFnr)
        gittIdentMedKontor(fnr, KontorId("1234"), periode)

        val uttrekk = service.hentBrukerdata(aktorId, internIdent.value)

        val identerIMapping = uttrekk.tabeller.first { it.navn == "ident_mapping" }.let { tabell ->
            val index = tabell.kolonner.indexOf("ident")
            tabell.rader.map { (it[index] as JsonPrimitive).content }
        }
        identerIMapping shouldContainExactlyInAnyOrder listOf(fnr.value, historiskFnr.value, aktorId.value)
        uttrekk.tabeller.map { it.navn } shouldBe listOf(
            "oppfolgingsperiode",
            "arbeidsoppfolgingskontor",
            "arenakontor",
            "geografisktilknytningkontor",
            "kontorhistorikk",
            "ident_mapping",
        )

        val tabeller = uttrekk.tabeller.associateBy { it.navn }
        tabeller.getValue("ident_mapping").rader shouldHaveSize 3
        tabeller.getValue("oppfolgingsperiode").rader shouldHaveSize 1
        tabeller.getValue("arbeidsoppfolgingskontor").rader shouldHaveSize 1
        tabeller.getValue("kontorhistorikk").rader shouldHaveSize 1
        tabeller.getValue("arenakontor").rader shouldHaveSize 0

        val arbeidsoppfolgingskontor = tabeller.getValue("arbeidsoppfolgingskontor")
        arbeidsoppfolgingskontor.kolonner shouldContain "kontor_id"
        val kontorIdIndex = arbeidsoppfolgingskontor.kolonner.indexOf("kontor_id")
        arbeidsoppfolgingskontor.rader.first()[kontorIdIndex] shouldBe JsonPrimitive("1234")
    }
}
