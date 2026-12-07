package no.nav.http

import arrow.core.Either
import arrow.core.flatten
import arrow.core.left
import arrow.core.right
import audit.Decision
import com.nimbusds.jose.util.DefaultResourceRetriever
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.application.log
import io.ktor.server.auth.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import no.nav.AuthResult
import no.nav.Authenticated
import no.nav.NavAnsatt
import no.nav.NotAuthenticated
import no.nav.audit.AuditLogger
import no.nav.audit.traceId
import no.nav.authenticateCall
import no.nav.db.Ident
import no.nav.db.IdentSomKanLagres
import no.nav.db.InvalidIdent
import no.nav.db.ValidIdent
import no.nav.db.table.FailedMessagesTable
import db.table.IdentMappingTable
import no.nav.AOPrincipal
import no.nav.domain.KontorId
import no.nav.domain.OppfolgingsperiodeId
import no.nav.getIssuer
import no.nav.http.client.poaoTilgang.HarIkkeTilgangTilBruker
import no.nav.http.client.poaoTilgang.TilgangTilBrukerOppslagFeil
import no.nav.http.client.poaoTilgang.TilgangTilBrukerResult
import no.nav.security.token.support.v3.RequiredClaims
import no.nav.security.token.support.v3.tokenValidationSupport
import no.nav.services.TilordningFeil
import no.nav.services.TilordningResultat
import no.nav.services.TilordningRetry
import no.nav.services.TilordningSuccessIngenEndring
import no.nav.services.TilordningSuccessKontorEndret
import no.nav.utils.OffsetDateTimeSerializer
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.slf4j.LoggerFactory
import services.InnsynService
import services.KontorRepubliseringService
import services.KontorSammenSlåing
import services.KontorSammenslåingService
import java.time.OffsetDateTime
import java.util.UUID

val log = LoggerFactory.getLogger("AdminModule")

class HttpReject(
    val status: HttpStatusCode,
    val message: String,
)

fun navAnsattOrUnauthorized(authResult: AuthResult): Either<HttpReject, NavAnsatt> {
    val navAnsatt = when (authResult) {
        is Authenticated -> authResult.principal as? NavAnsatt
        is NotAuthenticated -> {
            log.warn("Not authorized ${authResult.reason}")
            return HttpReject(HttpStatusCode.Unauthorized, "Not authorized").left()
        }
    } ?: return HttpReject(HttpStatusCode.Forbidden, "Må være navansatt").left()
    return navAnsatt.right()
}

fun Application.configureAdminModule(
    simulerKontorTilordning: suspend (ident: IdentSomKanLagres, erArbeidssøker: Boolean) -> TilordningResultat,
    kontorRepubliseringService: KontorRepubliseringService,
    kontorSammenslåingService: `KontorSammenslåingService`,
    innsynService: InnsynService,
    harLeseTilgang: suspend (AOPrincipal, Ident, traceId: String) -> TilgangTilBrukerResult,
) {
    routing {
        val config = environment.config

        fun AuthenticationConfig.setUpAdminAuth() {
            tokenValidationSupport(
                config = config,
                requiredClaims = RequiredClaims(
                    issuer = config.configList("no.nav.security.jwt.issuers").first().property("issuer_name")
                        .getString(),
                    claimMap = arrayOf("scp=admin"),
                ),
                resourceRetriever = DefaultResourceRetriever(),
                name = "poaoAdmin"
            )
        }

        pluginOrNull(Authentication)?.configure { setUpAdminAuth() }
            ?: install(Authentication) { setUpAdminAuth() }

        authenticate("poaoAdmin") {
            post("/admin/merge-kontorer") {
                Either.catch {
                    navAnsattOrUnauthorized(call.authenticateCall(environment.getIssuer()))
                        .map { navAnsatt -> call.receive<KontorSammenslåingBody>().toKontorSammenslåing() to navAnsatt }
                        .map { (input, navAnsatt) -> kontorSammenslåingService.slåSammenKontorer(navAnsatt,input) }
                }
                    .mapLeft { error ->
                        log.error("Feilet å sammenslå kontorer", error)
                        HttpReject(HttpStatusCode.InternalServerError, "Feilet å sammenslå kontorer: ${error.message}")
                    }
                    .flatten()
                    .fold(
                        ifLeft = { e -> call.respond(e.status,e.message) },
                        ifRight = { res -> call.respond(HttpStatusCode.OK) }
                    )
            }

            post("/admin/kontortelling") {
                Either.catch {
                    val input = call.receive<KontorSammenslåingBody>().toKontorSammenslåing()
                    kontorSammenslåingService.antallKontorerSomSkalEndres(input.fraKontorer)
                }
                    .mapLeft { error ->
                        log.error("Klarte ikke telle antall brukere som blir berørt av kontorsammenslåing", error)
                        HttpReject(HttpStatusCode.InternalServerError, "Klarte ikke telle antall brukere som blir berørt av kontorsammenslåing: ${error.message}")
                    }
                    .fold(
                        ifLeft = { e -> call.respond(e.status,e.message) },
                        ifRight = { result -> call.respond(HttpStatusCode.OK, result) }
                    )
            }

            post("/admin/republiser-arbeidsoppfolgingskontorendret") {
                runCatching {
                    log.info("Setter i gang async republisering av kontorer")
                    launch {
                        log.info("Starter republisering av kontorer...")
                        kontorRepubliseringService.republiserKontorer()
                        log.info("Fullført republisering av kontorer.")
                    }

                    call.respond(HttpStatusCode.Accepted, "Republisering startet")
                }.onFailure { e ->
                    log.error("Feil ved republisering av kontorer", e)

                    call.respond(
                        HttpStatusCode.InternalServerError,
                        "Klarte ikke starte republisering av kontorer: ${e.message} \n" + e.stackTraceToString()
                    )
                }
            }

            post("/admin/republiser-arbeidsoppfolgingskontorendret-utvalgte-perioder") {
                runCatching {
                    log.info("Setter i gang republisering av kontorer for utvalgte brukere")
                    val input = call.receive<OppfolgingsperiodeInputBody>()
                    val perioder = input.oppfolgingsperioder.split(",")
                        .map { OppfolgingsperiodeId(UUID.fromString(it)) }

                    kontorRepubliseringService.republiserKontorer(perioder)
                    call.respond(HttpStatusCode.Accepted, "Republisering av kontorer utvalgte brukere fullført.")
                }.onFailure { e ->
                    log.error("Feil ved republisering av kontorer for utvalgte brukere", e)

                    call.respond(
                        HttpStatusCode.InternalServerError,
                        "Klarte ikke starte republisering av kontorer for utvalgte brukere: ${e.message} \n" + e.stackTraceToString()
                    )
                }
            }

            post("/admin/republiser-arbeidsoppfolgingskontorendret-tombstone") {
                runCatching {
                    val input = call.receive<IdenterInputBody>()
                    kontorRepubliseringService.republiserTombstone(input.identer.split(","))
                    call.respond(HttpStatusCode.Accepted, "Republisering av tombstone for utvalgte brukere fullført.")
                }.onFailure { e ->
                    log.error("Feil ved republisering av tombstone for utvalgte brukere", e)
                    call.respond(
                        HttpStatusCode.InternalServerError,
                        "Klarte ikke starte republisering av tombstone for utvalgte brukere: ${e.message} \n" + e.stackTraceToString()
                    )
                }
            }

            delete("/admin/failed-messages/{id}") {
                val rawId = call.parameters["id"]
                val messageId = rawId?.toLongOrNull()
                if (messageId == null || messageId <= 0) {
                    call.respond(HttpStatusCode.BadRequest, "Ugyldig id: '$rawId'. Id må være et positivt heltall.")
                    return@delete
                }
                runCatching {
                    val deleted = transaction {
                        FailedMessagesTable.deleteWhere { FailedMessagesTable.id eq messageId } > 0
                    }
                    if (deleted) {
                        log.info("Slettet failed message med id=$messageId")
                        call.respond(HttpStatusCode.OK, "Melding med id=$messageId ble slettet.")
                    } else {
                        call.respond(HttpStatusCode.NotFound, "Fant ingen melding med id=$messageId.")
                    }
                }.onFailure { e ->
                    log.error("Feil ved sletting av failed message med id=$messageId", e)
                    call.respond(HttpStatusCode.InternalServerError, "Klarte ikke slette melding: ${e.message}")
                }
            }

            get("/admin/failed-messages") {
                runCatching {
                    val messages = transaction {
                        FailedMessagesTable.selectAll()
                            .orderBy(FailedMessagesTable.id to org.jetbrains.exposed.v1.core.SortOrder.ASC)
                            .map { row ->
                                FailedMessageResponse(
                                    id = row[FailedMessagesTable.id].value,
                                    topic = row[FailedMessagesTable.topic],
                                    messageKeyText = row[FailedMessagesTable.messageKeyText],
                                    humanReadableValue = row[FailedMessagesTable.humanReadableValue],
                                    failureReason = row[FailedMessagesTable.failureReason],
                                    retryCount = row[FailedMessagesTable.retryCount],
                                    queueTimestamp = row[FailedMessagesTable.queueTimestamp],
                                    lastAttemptTimestamp = row[FailedMessagesTable.lastAttemptTimestamp],
                                )
                            }
                    }
                    call.respond(HttpStatusCode.OK, messages)
                }.onFailure { e ->
                    log.error("Feil ved henting av failed messages", e)
                    call.respond(HttpStatusCode.InternalServerError, "Klarte ikke hente failed messages: ${e.message}")
                }
            }

            post("/admin/finn-kontor") {
                val principal = when (val authResult = call.authenticateCall(environment.getIssuer())) {
                    is Authenticated -> authResult.principal as? NavAnsatt
                    is NotAuthenticated -> {
                        log.warn("Not authorized ${authResult.reason}")
                        call.respond(HttpStatusCode.Unauthorized)
                        return@post
                    }
                } ?: throw IllegalStateException("Må være navansatt")

                val traceId = call.traceId()

                runCatching {
                    val bodyText = call.receiveText()
                    log.info("Setter i gang dry-run av kontor-ruting med input")
                    val input = Json.decodeFromString<IdenterInputBody>(bodyText)
                    val identer = input.identer.split(",")
                    val godkjenteIdenter =
                        identer.map { Ident.validateIdentSomKanLagres(it, Ident.HistoriskStatus.UKJENT) }
                    val result: Map<String, String> = godkjenteIdenter.associateWith { godkjentIdent ->
                        val res = simulerKontorTilordning(godkjentIdent, true)

                        AuditLogger.logAdminDryrunFinnKontor(
                            traceId = traceId,
                            principal = principal,
                            ident = godkjentIdent,
                            decision = Decision.Permit,
                        )

                        val output: String = when (res) {
                            is TilordningFeil -> res.message
                            is TilordningRetry -> res.message
                            TilordningSuccessIngenEndring -> "Ingen endring"
                            is TilordningSuccessKontorEndret -> """
                                FNR: ${godkjentIdent.value}
                                ao-kontor: ${res.kontorEndretEvent.aoKontorEndret?.tilordning?.kontorId?.id}
                                gt-kontor: ${res.kontorEndretEvent.gtKontorEndret?.tilordning?.kontorId?.id}
                            """.trimIndent()
                        }
                        output
                    }.mapKeys { it.key.value }
                    call.respond(
                        HttpStatusCode.Accepted,
                        result
                    )
                }.onFailure { e ->
                    log.error("Feil ved finn kontor", e)
                    call.respond(
                        HttpStatusCode.InternalServerError,
                        "Klarte ikke kjøre dry-run av kontor-ruting: ${e.message} \n" + e.stackTraceToString()
                    )
                }
            }

            post("/admin/hent-intern-ident") {
                runCatching {
                    val input = call.receive<IdentInputBody>()
                    val internId = transaction {
                        IdentMappingTable
                            .select(IdentMappingTable.internIdent)
                            .where { IdentMappingTable.id eq input.ident }
                            .map { it[IdentMappingTable.internIdent] }
                            .firstOrNull()
                    }
                    if (internId != null) {
                        call.respond(HttpStatusCode.OK, InternIdentResponse(internId))
                    } else {
                        call.respond(HttpStatusCode.NotFound, "Fant ingen intern ident for '${input.ident}'")
                    }
                }.onFailure { e ->
                    log.error("Feil ved oppslag av intern ident", e)
                    call.respond(HttpStatusCode.InternalServerError, "Klarte ikke slå opp intern ident: ${e.message}")
                }
            }

            post("/admin/identer-for-intern-ident") {
                runCatching {
                    val input = call.receive<InternIdentInputBody>()
                    val identer = transaction {
                        IdentMappingTable
                            .select(IdentMappingTable.id, IdentMappingTable.identType)
                            .where { (IdentMappingTable.internIdent eq input.internIdent) and (IdentMappingTable.historisk eq false) }
                            .map { it[IdentMappingTable.id].value to it[IdentMappingTable.identType].trim() }
                    }
                    if (identer.isEmpty()) {
                        call.respond(HttpStatusCode.NotFound, "Fant ingen identer for intern_ident '${input.internIdent}'")
                    } else {
                        val aktorId = identer.firstOrNull { it.second == "AKTOR_ID" }?.first?.trim()
                        val fnr = identer.firstOrNull { it.second == "FNR" }?.first?.trim()
                        call.respond(HttpStatusCode.OK, IdenterForInternIdentResponse(aktorId = aktorId, fnr = fnr))
                    }
                }.onFailure { e ->
                    log.error("Feil ved oppslag av identer for intern ident", e)
                    call.respond(HttpStatusCode.InternalServerError, "Klarte ikke slå opp identer: ${e.message}")
                }
            }

            post("/admin/innsyn") {
                val principal = when (val authResult = call.authenticateCall(environment.getIssuer())) {
                    is Authenticated -> authResult.principal as? NavAnsatt
                    is NotAuthenticated -> {
                        log.warn("Not authorized ${authResult.reason}")
                        call.respond(HttpStatusCode.Unauthorized)
                        return@post
                    }
                } ?: throw IllegalStateException("Må være navansatt")

                val input = call.receive<IdentInputBody>()
                val ident = when (val validering = Ident.validate(input.ident, Ident.HistoriskStatus.UKJENT)) {
                    is InvalidIdent -> {
                        call.respond(HttpStatusCode.BadRequest, "Ugyldig ident: ${validering.message}")
                        return@post
                    }
                    is ValidIdent -> validering.ident
                }
                val result = harLeseTilgang(principal, ident, UUID.randomUUID().toString())
                if (result is HarIkkeTilgangTilBruker) {
                    AuditLogger.logAdminHentDataForInnsyn(
                        traceId = call.traceId(),
                        principal = principal,
                        ident = ident,
                        decision = Decision.Deny,
                    )
                    log.warn("Nav-ansatt har ikke lov å se informasjon om bruker")
                    call.respond(HttpStatusCode.Forbidden, "Nav-ansatt har ikke lov å se informasjon om denne brukeren")
                    return@post
                }
                if (result is TilgangTilBrukerOppslagFeil) throw Exception("Klarte ikke sjekke om nav-ansatt har tilgang til å hente data for bruker: ${result.message}")

                val internIdent = transaction {
                    IdentMappingTable
                        .select(IdentMappingTable.internIdent)
                        .where { IdentMappingTable.id eq input.ident }
                        .map { it[IdentMappingTable.internIdent] }
                        .firstOrNull()
                }
                if (internIdent == null) {
                    call.respond(HttpStatusCode.NotFound, "Fant ingen intern ident")
                    return@post
                }

                runCatching {
                    AuditLogger.logAdminHentDataForInnsyn(
                        traceId = call.traceId(),
                        principal = principal,
                        ident = ident,
                        decision = Decision.Permit,
                    )
                    innsynService.hentBrukerdata(ident, internIdent)
                }
                    .onSuccess { call.respond(HttpStatusCode.OK, it) }
                    .onFailure { e ->
                        log.error("Feil ved uttrekk av data for innsyn", e)
                        call.respond(HttpStatusCode.InternalServerError, "Klarte ikke hente data for innsyn: ${e.message}")
                    }
            }
        }
    }
}

@Serializable
private data class FailedMessageResponse(
    val id: Long,
    val topic: String,
    val messageKeyText: String,
    val humanReadableValue: String?,
    val failureReason: String,
    val retryCount: Int,
    @Serializable(with = OffsetDateTimeSerializer::class) val queueTimestamp: OffsetDateTime,
    @Serializable(with = OffsetDateTimeSerializer::class) val lastAttemptTimestamp: OffsetDateTime?,
)

@Serializable
private data class IdenterInputBody(val identer: String)

@Serializable
private data class OppfolgingsperiodeInputBody(
    val oppfolgingsperioder: String // Kommeseparert liste over oppfolgingsperioder-id-er
)

@Serializable
private data class KontorSammenslåingBody(
    val fraKontorer: List<String>,
    val tilKontor: String
) {
    fun toKontorSammenslåing(): KontorSammenSlåing {
        return `KontorSammenSlåing`(
            this.fraKontorer.map { fraKontor -> KontorId(fraKontor) },
            KontorId(this.tilKontor)
        )
    }
}

@Serializable
private data class IdentInputBody(val ident: String)

@Serializable
private data class InternIdentResponse(val internIdent: Long)

@Serializable
private data class InternIdentInputBody(val internIdent: Long)

@Serializable
private data class IdenterForInternIdentResponse(val aktorId: String?, val fnr: String?)
