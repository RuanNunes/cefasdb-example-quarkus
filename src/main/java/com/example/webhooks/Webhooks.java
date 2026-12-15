package com.example.webhooks;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import org.eclipse.microprofile.config.inject.ConfigProperty;

@Path("/")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
public class Webhooks {
    private static final String TABLE = "quarkus_webhooks";
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final ObjectMapper json;
    private final URI endpoint;

    @Inject
    Webhooks(ObjectMapper json, @ConfigProperty(name = "cefas.url") URI endpoint) {
        this.json = json;
        this.endpoint = endpoint;
    }

    void initialize(@Observes StartupEvent event) throws IOException, InterruptedException {
        var response = post("/v1/tables", Map.of("name", TABLE, "keySchema", Map.of("pk", "id")));
        if (response.statusCode() != 201 && response.statusCode() != 409) {
            throw new IllegalStateException("CefasDB table creation failed (HTTP " + response.statusCode() + ")");
        }
    }

    @GET
    @Path("/readyz")
    public Response ready() {
        var request = HttpRequest.newBuilder(endpoint.resolve("/readyz"))
            .timeout(Duration.ofSeconds(3))
            .GET()
            .build();
        try {
            var response = client.send(request, HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() != 200) {
                throw new WebApplicationException("CefasDB is not ready (HTTP " + response.statusCode() + ")", 503);
            }
            return Response.noContent().build();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new WebApplicationException("CefasDB health check interrupted", e, 503);
        } catch (IOException e) {
            throw new WebApplicationException("CefasDB health check failed", e, 503);
        }
    }

    @POST
    @Path("/webhooks")
    public Response receive(Receipt receipt) {
        if (receipt == null || receipt.id() == null || receipt.id().isBlank()
                || receipt.type() == null || receipt.type().isBlank()) {
            return Response.status(400).entity(Map.of("error", "Expected nonblank id and type")).build();
        }
        try {
            var response = post("/v1/PutItem", Map.of(
                "table", TABLE,
                "item", Map.of("id", Map.of("S", receipt.id()), "type", Map.of("S", receipt.type())),
                "condition", "attribute_not_exists(id)"
            ));
            if (response.statusCode() == 412) {
                return Response.status(409).entity(Map.of("error", "Webhook already received")).build();
            }
            if (response.statusCode() != 200) {
                throw new WebApplicationException("CefasDB write returned HTTP " + response.statusCode(), 502);
            }
            return Response.status(201).entity(receipt).build();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new WebApplicationException("CefasDB write interrupted", e, 502);
        } catch (IOException e) {
            throw new WebApplicationException("CefasDB write failed", e, 502);
        }
    }

    private HttpResponse<Void> post(String path, Map<String, ?> payload) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(endpoint.resolve(path))
            .header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(5))
            .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload)))
            .build();
        return client.send(request, HttpResponse.BodyHandlers.discarding());
    }

    public record Receipt(String id, String type) {}
}
