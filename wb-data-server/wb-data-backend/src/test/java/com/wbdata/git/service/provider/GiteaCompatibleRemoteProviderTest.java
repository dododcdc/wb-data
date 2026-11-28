package com.wbdata.git.service.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class GiteaCompatibleRemoteProviderTest {

    @Test
    void validateToken_callsApiV1UserWithTokenHeaderAndMapsErrors() {
        for (String providerName : new String[]{"codeberg", "forgejo", "gitea"}) {
            RestTemplate restTemplate = new RestTemplate();
            MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
            GiteaCompatibleRemoteProvider provider = new GiteaCompatibleRemoteProvider(
                    providerName, "alice", "secret-pat", "https://git.example.com/", restTemplate, new ObjectMapper());

            server.expect(requestTo("https://git.example.com/api/v1/user"))
                    .andExpect(method(HttpMethod.GET))
                    .andExpect(header(HttpHeaders.AUTHORIZATION, "token secret-pat"))
                    .andRespond(withSuccess("{\"login\":\"alice\"}", MediaType.APPLICATION_JSON));

            provider.validateToken();
            server.verify();

            server.reset();
            server.expect(requestTo("https://git.example.com/api/v1/user"))
                    .andRespond(withStatus(HttpStatus.UNAUTHORIZED));
            assertThatThrownBy(provider::validateToken)
                    .isInstanceOf(ResponseStatusException.class)
                    .extracting(ex -> ((ResponseStatusException) ex).getStatusCode())
                    .isEqualTo(HttpStatus.BAD_REQUEST);

            server.reset();
            server.expect(requestTo("https://git.example.com/api/v1/user"))
                    .andRespond(withStatus(HttpStatus.FORBIDDEN));
            assertThatThrownBy(provider::validateToken)
                    .isInstanceOf(ResponseStatusException.class)
                    .extracting(ex -> ((ResponseStatusException) ex).getStatusCode())
                    .isEqualTo(HttpStatus.FORBIDDEN);

            server.reset();
            server.expect(requestTo("https://git.example.com/api/v1/user"))
                    .andRespond(withStatus(HttpStatus.NOT_FOUND));
            assertThatThrownBy(provider::validateToken)
                    .isInstanceOf(ResponseStatusException.class)
                    .extracting(ex -> ((ResponseStatusException) ex).getStatusCode())
                    .isEqualTo(HttpStatus.BAD_REQUEST);
        }
    }

    @Test
    void repositoryExists_checksApiV1ReposAndHandlesNotFoundAndAuthErrors() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        GiteaCompatibleRemoteProvider provider = new GiteaCompatibleRemoteProvider(
                "codeberg", "alice", "pat-123", "https://codeberg.org", restTemplate, new ObjectMapper());

        server.expect(requestTo("https://codeberg.org/api/v1/repos/alice/wb-data-1"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "token pat-123"))
                .andRespond(withSuccess("{\"id\":1}", MediaType.APPLICATION_JSON));
        assertThat(provider.repositoryExists("wb-data-1")).isTrue();
        server.verify();

        server.reset();
        server.expect(requestTo("https://codeberg.org/api/v1/repos/alice/wb-data-1"))
                .andRespond(withStatus(HttpStatus.NOT_FOUND));
        assertThat(provider.repositoryExists("wb-data-1")).isFalse();

        server.reset();
        server.expect(requestTo("https://codeberg.org/api/v1/repos/alice/wb-data-1"))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED));
        assertThatThrownBy(() -> provider.repositoryExists("wb-data-1"))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(ex -> ((ResponseStatusException) ex).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        server.reset();
        server.expect(requestTo("https://codeberg.org/api/v1/repos/alice/wb-data-1"))
                .andRespond(withStatus(HttpStatus.FORBIDDEN));
        assertThatThrownBy(() -> provider.repositoryExists("wb-data-1"))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(ex -> ((ResponseStatusException) ex).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void createRepository_postsToApiV1UserReposAndIgnoresConflict() {
        RestTemplate restTemplate = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(restTemplate);
        GiteaCompatibleRemoteProvider provider = new GiteaCompatibleRemoteProvider(
                "forgejo", "alice", "pat-456", "https://forgejo.example.com///", restTemplate, new ObjectMapper());

        server.expect(requestTo("https://forgejo.example.com/api/v1/user/repos"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "token pat-456"))
                .andExpect(content().json("{\"name\":\"wb-data-2\",\"private\":true,\"description\":\"wb-data offline repo\",\"auto_init\":false}"))
                .andRespond(withStatus(HttpStatus.CREATED));

        provider.createRepository("wb-data-2", true);
        server.verify();

        server.reset();
        server.expect(requestTo("https://forgejo.example.com/api/v1/user/repos"))
                .andRespond(withStatus(HttpStatus.CONFLICT));
        provider.createRepository("wb-data-2", true);
        server.verify();

        assertThat(provider.provider()).isEqualTo("forgejo");
        assertThat(provider.buildDisplayUrl("wb-data-2"))
                .isEqualTo("https://forgejo.example.com/alice/wb-data-2.git");
    }
}
