package com.example.products;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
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
import java.util.regex.Pattern;
import org.eclipse.microprofile.config.inject.ConfigProperty;

@Path("/")
@Produces(MediaType.APPLICATION_JSON)
public class Products {
    private static final String TABLE = "products";
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final long MAX_PRICE_CENTS = 1_000_000_000L;
    private static final int MAX_NAME_LENGTH = 200;

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final ObjectMapper json;
    private final URI endpoint;

    @Inject
    Products(ObjectMapper json, @ConfigProperty(name = "cefas.url") URI endpoint) {
        this.json = json;
        this.endpoint = endpoint;
    }

    void initialize(@Observes StartupEvent event) {
        var status = call("/v1/tables", Map.of("name", TABLE, "keySchema", Map.of("pk", "id"))).status();
        if (status != 201 && status != 409) {
            throw new IllegalStateException("CefasDB table creation failed (HTTP " + status + ")");
        }
    }

    @GET
    @Path("/readyz")
    public Response ready() {
        var request = HttpRequest.newBuilder(endpoint.resolve("/readyz")).timeout(Duration.ofSeconds(3)).GET().build();
        try {
            if (client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() == 200) {
                return Response.noContent().build();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            // Reported as not ready below.
        }
        throw error(503, "CefasDB is not ready");
    }

    @POST
    @Path("/products")
    public Response create(String body) {
        var fields = parse(body);
        var product = product(fields.path("id").isTextual() ? fields.get("id").textValue() : null, fields);
        if (write(product, "attribute_not_exists(id)") == 412) {
            throw error(409, "Product already exists");
        }
        return Response.created(URI.create("/products/" + product.id())).entity(product).build();
    }

    @GET
    @Path("/products/{id}")
    public Product read(@PathParam("id") String id) {
        requireKnownId(id);
        var response = call("/v1/GetItem", Map.of("table", TABLE, "key", key(id), "consistency", "strong"));
        var body = response.body();
        if (response.status() != 200 || body == null || !body.path("found").isBoolean()) {
            throw badGateway(response.status());
        }
        if (!body.get("found").booleanValue()) {
            throw notFound();
        }
        var item = body.path("item");
        var name = item.path("name").path("S");
        var cents = item.path("priceCents").path("N");
        try {
            if (!name.isTextual() || !cents.isTextual()) {
                throw new NumberFormatException("Missing product attributes");
            }
            return new Product(id, name.textValue(), Long.parseLong(cents.textValue()));
        } catch (NumberFormatException e) {
            throw error(502, "Invalid stored product");
        }
    }

    @PUT
    @Path("/products/{id}")
    public Product update(@PathParam("id") String id, String body) {
        requireKnownId(id);
        var product = product(id, parse(body));
        if (write(product, "attribute_exists(id)") == 412) {
            throw notFound();
        }
        return product;
    }

    @DELETE
    @Path("/products/{id}")
    public Response delete(@PathParam("id") String id) {
        requireKnownId(id);
        var status = call("/v1/DeleteItem", Map.of("table", TABLE, "key", key(id),
            "condition", "attribute_exists(id)")).status();
        if (status == 412) {
            throw notFound();
        }
        if (status != 200) {
            throw badGateway(status);
        }
        return Response.noContent().build();
    }

    private int write(Product product, String condition) {
        var status = call("/v1/PutItem", Map.of("table", TABLE, "condition", condition, "item", Map.of(
            "id", Map.of("S", product.id()),
            "name", Map.of("S", product.name()),
            "priceCents", Map.of("N", Long.toString(product.priceCents()))
        ))).status();
        if (status != 200 && status != 412) {
            throw badGateway(status);
        }
        return status;
    }

    private Result call(String path, Map<String, ?> payload) {
        try {
            var request = HttpRequest.newBuilder(endpoint.resolve(path))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(5))
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload)))
                .build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            var status = response.statusCode();
            return new Result(status, status == 200 ? json.readTree(response.body()) : null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw error(502, "CefasDB request interrupted");
        } catch (IOException e) {
            throw error(502, "CefasDB request failed");
        }
    }

    private JsonNode parse(String body) {
        try {
            var node = body == null || body.isBlank() ? null : json.readTree(body);
            if (node == null || !node.isObject()) {
                throw invalid();
            }
            return node;
        } catch (JsonProcessingException e) {
            throw invalid();
        }
    }

    private static Product product(String id, JsonNode fields) {
        var name = fields.path("name");
        var price = fields.path("priceCents");
        if (id == null || !ID.matcher(id).matches()
                || !name.isTextual() || name.textValue().isBlank() || name.textValue().length() > MAX_NAME_LENGTH
                || !price.isIntegralNumber() || !price.canConvertToLong()
                || price.longValue() < 0 || price.longValue() > MAX_PRICE_CENTS) {
            throw invalid();
        }
        return new Product(id, name.textValue(), price.longValue());
    }

    private static void requireKnownId(String id) {
        if (!ID.matcher(id).matches()) {
            throw notFound();
        }
    }

    private static Map<String, ?> key(String id) {
        return Map.of("id", Map.of("S", id));
    }

    private static WebApplicationException invalid() {
        return error(400, "Invalid product");
    }

    private static WebApplicationException notFound() {
        return error(404, "Product not found");
    }

    private static WebApplicationException badGateway(int status) {
        return error(502, "CefasDB returned HTTP " + status);
    }

    private static WebApplicationException error(int status, String message) {
        return new WebApplicationException(Response.status(status)
            .type(MediaType.APPLICATION_JSON)
            .entity(Map.of("error", message))
            .build());
    }

    public record Product(String id, String name, long priceCents) {}

    private record Result(int status, JsonNode body) {}
}
