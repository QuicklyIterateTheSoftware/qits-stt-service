package eu.wohlben.qits.stt.contracts.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.pact.consumer.ConsumerPact;
import eu.wohlben.qits.pact.consumer.GoldenInteraction;
import eu.wohlben.qits.pact.consumer.GoldenMasters;
import eu.wohlben.qits.pact.consumer.Trigger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.jose4j.jwk.JsonWebKey;
import org.jose4j.jwk.JsonWebKeySet;
import org.jose4j.jwk.RsaJsonWebKey;
import org.junit.jupiter.api.Test;

/**
 * <b>What this service asks qits-idp-service</b>: the tenant's two reads at the first bearer
 * (discovery, then the JWKS), and the calls of qits-ingress-core's gate (qits-3260), made only with
 * {@code tls: wildcard}: a caller's Basic client id and secret spent as it came, a {@code qits_tok_}
 * value introspected with this service's own client, and a {@code qits-session} cookie on a session
 * path. {@link IngressIdpPactTest} makes the gate's rows with the library's own {@code IdpCalls}.
 *
 * <p>The pact is {@code pacts/qits-stt-service_qits-idp-service.json}; {@code -Dgolden.update=true}
 * rewrites it.
 */
class IdpPactTest {

  static final String CONSUMER = "qits-stt-service";

  static final GoldenMasters IDP = GoldenMasters.of("qits-idp-service", "qits-idp");

  static final String STATE = "a published signing key";

  /** The tenant resolves its keys late ({@code jwks.resolve-early=false}): at the first bearer. */
  static final Trigger FIRST_BEARER = Trigger.of("call", "call", "quarkus-oidc (the first bearer)");

  static final GoldenInteraction DISCOVERY =
      GoldenInteraction.of(FIRST_BEARER, STATE, "getOpenIdConfiguration")
          .consumes("issuer", "jwks_uri")
          .exact("issuer");

  static final GoldenInteraction JWKS =
      GoldenInteraction.of(FIRST_BEARER, STATE, "getJwks")
          .consumes("keys[].kid", "keys[].kty", "keys[].n", "keys[].e", "keys[].alg", "keys[].use");

  /** A caller's Basic client id and secret, relayed verbatim to {@code POST /idp/token}. */
  static final GoldenInteraction GRANT =
      GoldenInteraction.of(
              Trigger.of("call", "call", "qits-ingress-core's gate (a Basic client id and secret)"),
              "a service client with the system role",
              "issueToken")
          .header("Authorization", "{authorization}")
          .consumes("access_token");

  /** A {@code qits_tok_} value, asked about with this service's own client. */
  static final GoldenInteraction INTROSPECT =
      GoldenInteraction.of(
              Trigger.of("call", "call", "qits-ingress-core's gate (a qits_tok_ value)"),
              "a commissioned token",
              "introspectToken")
          .header("Authorization", "{authorization}")
          .consumes("accessToken", "expiresIn");

  /** idp's refusal of a deleted token: only the status is read. */
  static final GoldenInteraction INTROSPECT_REFUSED =
      GoldenInteraction.of(
              Trigger.of("call", "call", "qits-ingress-core's gate (a deleted qits_tok_ value)"),
              "a commissioned token that was deleted",
              "introspectToken")
          .header("Authorization", "{authorization}");

  /** A browser's {@code qits-session} cookie on a session path (swagger-ui, the API document). */
  static final GoldenInteraction SESSION =
      GoldenInteraction.of(
              Trigger.of("call", "call", "qits-ingress-core's session gate (a session cookie)"),
              "a signed-in person",
              "introspectSession")
          .header("Authorization", "{authorization}")
          .consumes("userId", "expiresAt");

  /** idp's answer for a session it does not know: only the status is read. */
  static final GoldenInteraction SESSION_REFUSED =
      GoldenInteraction.of(
              Trigger.of("call", "call", "qits-ingress-core's session gate (an unknown cookie)"),
              "no session with the given token",
              "introspectSession")
          .header("Authorization", "{authorization}");

  static final ConsumerPact PACT =
      ConsumerPact.of(
          CONSUMER,
          IDP,
          DISCOVERY,
          JWKS,
          GRANT,
          INTROSPECT,
          INTROSPECT_REFUSED,
          SESSION,
          SESSION_REFUSED);

  private static final ObjectMapper JSON = new ObjectMapper();

  @Test
  void quarkusOidcReadsTheDiscoveryDocument() {
    PACT.run(
        DISCOVERY,
        (url, recorded) -> {
          JsonNode doc = JSON.readTree(get(url + recorded.path()));
          assertTrue(doc.path("issuer").isTextual(), "issuer: " + doc);
          URI.create(doc.path("jwks_uri").asText());
        });
  }

  @Test
  void quarkusOidcFindsThePublishedSigningKey() {
    PACT.run(
        JWKS,
        (url, recorded) -> {
          JsonWebKeySet keys = new JsonWebKeySet(get(url + recorded.path()));
          JsonWebKey key =
              keys.findJsonWebKey(
                  recorded.params().get("kid"), RsaJsonWebKey.KEY_TYPE, "sig", "RS256");
          assertNotNull(key, () -> "an RSA signing key for RS256 in " + keys.getJsonWebKeys());
        });
  }

  @Test
  void theCommittedPactIsWhatTheRowsWrite() {
    PACT.compareOrWritePactFile();
  }

  @Test
  void everyInteractionCarriesBothReferences() {
    PACT.assertEveryInteractionCarriesBothReferences();
    assertEquals(7, PACT.recorded().size(), "all seven rows recorded: " + PACT.unrecorded());
  }

  private static String get(String url) throws Exception {
    HttpResponse<String> answer =
        HttpClient.newHttpClient()
            .send(
                HttpRequest.newBuilder(URI.create(url)).header("Accept", "application/json").build(),
                HttpResponse.BodyHandlers.ofString());
    assertEquals(200, answer.statusCode(), answer.body());
    return answer.body();
  }
}
