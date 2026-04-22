package netty.leaks;

import io.micronaut.context.ApplicationContext;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.HttpResponse;
import io.micronaut.http.HttpStatus;
import io.micronaut.http.MediaType;
import io.micronaut.http.annotation.Controller;
import io.micronaut.http.annotation.Post;
import io.micronaut.http.client.HttpClient;
import io.micronaut.http.client.exceptions.HttpClientResponseException;
import io.micronaut.http.client.multipart.MultipartBody;
import io.micronaut.http.multipart.StreamingFileUpload;
import io.micronaut.runtime.server.EmbeddedServer;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import io.micronaut.test.leak.JupiterLeakPresenceExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import reactor.core.publisher.Mono;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@MicronautTest
@ExtendWith(JupiterLeakPresenceExtension.class)
class MultipartLeakTest {

    @Controller("/probe-file-first")
    public static class FileFirstProbeController {
        /**
         * The {@code StreamingFileUpload} + async return combo
         * Note the {@code CompletedFileUpload} is not relevant.
         */
        @Post(uri = "/upload", consumes = MediaType.MULTIPART_FORM_DATA)
        public Mono<String> upload(String hello, StreamingFileUpload file) throws Exception {
            File tmp = File.createTempFile("probe-", ".bin");
            return Mono.from(file.transferTo(tmp)).map(ok -> hello + ":" + tmp.getName());
        }
    }

    @Test
    void oversizedFilePartFirst_leaks() throws Exception {
        Path tmp = Files.createTempFile("probe-", ".bin");
        try {
            /**
             * 5MB as the {@code micronaut.server.multipart.max-file-size} is defaults to 1MB
             */
            byte[] payload = new byte[5 * 1024 * 1024];
            Arrays.fill(payload, (byte) 'a');
            Files.write(tmp, payload);

            try (
                ApplicationContext ctx = ApplicationContext.run(
                    Map.of("micronaut.server.max-request-size", "10GB")
                );
                EmbeddedServer server = ctx.getBean(EmbeddedServer.class).start();
                HttpClient client = HttpClient.create(server.getURL())
            ) {
                MultipartBody body = MultipartBody.builder()
                    // file part FIRST, hello part second — this order is the leak trigger
                    .addPart("file", tmp.getFileName().toString(), MediaType.APPLICATION_OCTET_STREAM_TYPE, tmp.toFile())
                    .addPart("hello", "world")
                    .build();

                HttpRequest<MultipartBody> req = HttpRequest
                    .POST("/probe-file-first/upload", body)
                    .contentType(MediaType.MULTIPART_FORM_DATA_TYPE);

                HttpStatus status;
                try {
                    HttpResponse<String> response = client.toBlocking().exchange(req, String.class);
                    status = response.getStatus();
                } catch (HttpClientResponseException e) {
                    status = e.getStatus();
                }

                // Content Too Large
                assertThat(status.getCode()).isEqualTo(413);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
