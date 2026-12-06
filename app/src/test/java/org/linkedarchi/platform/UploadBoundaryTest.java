package org.linkedarchi.platform;

import static org.junit.jupiter.api.Assertions.*;
import com.sun.net.httpserver.Headers;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class UploadBoundaryTest {
    @TempDir Path temporary;

    private Path xml(String text) throws Exception {
        Path file = temporary.resolve("upload.xml");
        Files.writeString(file, text);
        return file;
    }

    private String model(String inside) {
        return "<model xmlns=\"" + Uploads.NAMESPACE + "\" identifier=\"stable-id\">" + inside + "</model>";
    }

    @Test void parsesEntireExchangeAndCountsSourceConcepts() throws Exception {
        var source = Uploads.inspect(xml(model("<elements><element identifier=\"e\"/></elements>"
                + "<relationships><relationship identifier=\"r\"/></relationships>"
                + "<views><diagrams><view identifier=\"v\"/></diagrams></views>")));
        assertEquals("stable-id", source.identifier());
        assertEquals(1, source.elements());
        assertEquals(1, source.relationships());
        assertEquals(1, source.views());
    }

    @Test void rejectsDoctypeAndExternalEntityBeforeConverter() throws Exception {
        Path file = xml("<!DOCTYPE model [<!ENTITY leak SYSTEM \"file:///etc/passwd\">]>"
                + model("<name>&leak;</name>"));
        assertThrows(Uploads.InvalidUpload.class, () -> Uploads.inspect(file));
    }

    @Test void rejectsInternalEntityAndMalformedTrailingDocument() throws Exception {
        Path file = xml("<!DOCTYPE model [<!ENTITY expanded \"text\">]>" + model("<name>&expanded;</name>"));
        assertThrows(Uploads.InvalidUpload.class, () -> Uploads.inspect(file));
        Path malformed = xml(model("") + "<extra/>");
        assertThrows(Uploads.InvalidUpload.class, () -> Uploads.inspect(malformed));
    }

    @Test void rejectsWrongNamespaceNativeArchiAndMissingId() throws Exception {
        for (String input : new String[]{"<model identifier=\"x\"/>",
                "<archimate:model xmlns:archimate=\"http://www.archimatetool.com/archimate\" id=\"x\"/>",
                "<model xmlns=\"" + Uploads.NAMESPACE + "\"/>"}) {
            Path file = xml(input);
            assertThrows(Uploads.InvalidUpload.class, () -> Uploads.inspect(file));
        }
    }

    @Test void streamingLimitStopsBeforeWritingBeyondLimit() throws Exception {
        var output = new ByteArrayOutputStream();
        var failure = assertThrows(Uploads.InvalidUpload.class,
                () -> Uploads.copyBounded(new ByteArrayInputStream(new byte[5]), output, 4));
        assertEquals(413, failure.status);
        assertTrue(output.size() <= 4);
        assertThrows(Uploads.InvalidUpload.class,
                () -> Uploads.copyBounded(new ByteArrayInputStream(new byte[0]), output, 4));
    }

    @Test void filenamesCannotChoosePathsOrInjectHeaders() throws Exception {
        assertEquals("name_.xml", Uploads.filename("..%2F..%2Fname%0A.xml"));
        assertEquals("model.xml", Uploads.filename(".."));
        assertEquals("model.xml", Uploads.filename("C%3A%5Ctmp%5Cmodel.xml"));
        assertThrows(Uploads.InvalidUpload.class, () -> Uploads.filename("bad%ZZ"));
        assertEquals(160, Uploads.filename("x".repeat(200)).length());
        assertEquals(Uploads.modelId("stable-id"), Uploads.modelId("stable-id"));
        assertNotEquals(Uploads.modelId("stable-id"), Uploads.modelId("other-id"));
    }

    @Test void sameOriginAndCurlAllowedButCrossSiteAndRebindingRejected() throws Exception {
        Headers headers = new Headers();
        headers.set("Host", "127.0.0.1:18082");
        assertDoesNotThrow(() -> LocalPlatformApp.validateMutation(headers));
        headers.set("Origin", "http://127.0.0.1:18082");
        headers.set("Sec-Fetch-Site", "same-origin");
        assertDoesNotThrow(() -> LocalPlatformApp.validateMutation(headers));
        headers.set("Origin", "http://127.0.0.1:9999");
        assertThrows(Uploads.InvalidUpload.class, () -> LocalPlatformApp.validateMutation(headers));
        headers.remove("Origin");
        headers.set("Sec-Fetch-Site", "same-site");
        assertThrows(Uploads.InvalidUpload.class, () -> LocalPlatformApp.validateMutation(headers));
        headers.remove("Sec-Fetch-Site");
        headers.set("Host", "attacker.example:18082");
        assertThrows(Uploads.InvalidUpload.class, () -> LocalPlatformApp.validateMutation(headers));
    }

    @Test void jsonEscapesControlCharactersAndQuotes() {
        assertEquals("\"a\\\"\\\\\\n\\u003c\"", Json.encode("a\"\\\n<"));
    }
}
