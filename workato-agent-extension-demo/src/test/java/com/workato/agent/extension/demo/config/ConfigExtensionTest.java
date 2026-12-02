package com.workato.agent.extension.demo.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.workato.agent.extension.test.AgentExtensionHarness;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.test.web.servlet.MvcResult;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

class ConfigExtensionTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @RegisterExtension
    static AgentExtensionHarness agent = AgentExtensionHarness.extension("config")
            .yaml("extensions/config.yml")              // profile: greeting=Hello
            .connection("username", "Victor");          // per-connection value

    private static Map<?, ?> show(AgentExtensionHarness h) throws Exception {
        return show(h, null);
    }

    private static Map<?, ?> show(AgentExtensionHarness h, String note) throws Exception {
        var req = get(h.urlFor("/show"));
        if (note != null) {
            req = req.param("note", note);
        }
        MvcResult result = h.mockMvc().perform(req).andReturn();
        assertEquals(200, result.getResponse().getStatus(),
                "unexpected status, body=" + result.getResponse().getContentAsString());
        return MAPPER.readValue(result.getResponse().getContentAsString(), Map.class);
    }

    @Test
    void allFourReadPathsReturnTheConfiguredValues() throws Exception {
        Map<?, ?> body = show(agent);

        assertEquals("config", body.get("profileName"));

        // Both profile read paths see the same YAML value.
        assertEquals("Hello", body.get("greetingFromProfileMap"));
        assertEquals("Hello", body.get("greetingFromValue"));

        // Both connection read paths see the same connection value.
        assertEquals("Victor", body.get("usernameFromConnectionMap"));
        assertEquals("Victor", body.get("usernameFromValue"));
    }

    @Test
    void showEchoesTheNoteQueryParameter() throws Exception {
        Map<?, ?> body = show(agent, "hello from the recipe");
        assertEquals("hello from the recipe", body.get("note"));
    }

    @Test
    void showReturnsNoneMarkerWhenNoteIsAbsent() throws Exception {
        Map<?, ?> body = show(agent);  // no `note` param
        assertEquals("(none)", body.get("note"));
    }

    @Test
    void contentHashIsLowercaseHexSha256() throws Exception {
        Map<?, ?> body = show(agent);

        Object hash = body.get("connectionContentHash");
        assertInstanceOf(String.class, hash, "hash should be a string");
        String s = (String) hash;
        assertEquals(64, s.length(), "SHA-256 hex is 64 chars");
        assertTrue(s.matches("[0-9a-f]+"), "lowercase hex only, got: " + s);
    }

    @Test
    void contentHashIsStableForIdenticalConnection() throws Exception {
        assertEquals(show(agent).get("connectionContentHash"),
                show(agent).get("connectionContentHash"));
    }

    @Test
    void contentHashDiffersForDifferentConnection() throws Exception {
        AgentExtensionHarness other = AgentExtensionHarness.extension("config-alt")
                .controller(ConfigExtension.class)
                .property("greeting", "Hello")
                .connection("username", "Someone-Else")
                .start();
        try {
            assertNotEquals(show(agent).get("connectionContentHash"),
                    show(other).get("connectionContentHash"));
        } finally {
            other.stop();
        }
    }

    @Test
    void missingProfileKeyFallsBackToDefaultOnValueAndNullOnMap() throws Exception {
        // No greeting in the profile — plain-field @Value falls back to "unset" (the default
        // spelled out in the annotation); the Map view returns null (the key is simply absent).
        AgentExtensionHarness noGreeting = AgentExtensionHarness.extension("config-no-greeting")
                .controller(ConfigExtension.class)
                .connection("username", "Victor")
                .start();
        try {
            Map<?, ?> body = show(noGreeting);
            assertNull(body.get("greetingFromProfileMap"));
            assertEquals("unset", body.get("greetingFromValue"));
        } finally {
            noGreeting.stop();
        }
    }

    @Test
    void missingConnectionKeyFallsBackToDefaultOnValueAndNullOnMap() throws Exception {
        AgentExtensionHarness noUser = AgentExtensionHarness.extension("config-no-user")
                .controller(ConfigExtension.class)
                .property("greeting", "Hello")
                .start();
        try {
            Map<?, ?> body = show(noUser);
            assertNull(body.get("usernameFromConnectionMap"));
            assertEquals("unset", body.get("usernameFromValue"));
        } finally {
            noUser.stop();
        }
    }

    @Test
    void checkRejectsUsernameOf10OrFewerCharsWith400AndErrorField() throws Exception {
        // Default harness: username=Victor (len 6) <= 10 → 400 with JSON {"error": "..."}
        MvcResult res = agent.mockMvc()
                .perform(get(agent.urlFor("/check")))
                .andReturn();

        assertEquals(400, res.getResponse().getStatus(),
                "body=" + res.getResponse().getContentAsString());
        Map<?, ?> body = MAPPER.readValue(res.getResponse().getContentAsString(), Map.class);
        assertEquals("Username must be longer than 10 characters (got 6)", body.get("error"));
    }

    @Test
    void checkAcceptsUsernameLongerThan10Chars() throws Exception {
        AgentExtensionHarness longUser = AgentExtensionHarness.extension("config-long-user")
                .controller(ConfigExtension.class)
                .property("greeting", "Hello")
                .connection("username", "LongEnoughUsername")   // len 18
                .start();
        try {
            MvcResult res = longUser.mockMvc()
                    .perform(get(longUser.urlFor("/check")))
                    .andReturn();

            assertEquals(200, res.getResponse().getStatus(),
                    "body=" + res.getResponse().getContentAsString());
            Map<?, ?> body = MAPPER.readValue(res.getResponse().getContentAsString(), Map.class);
            assertEquals(Boolean.TRUE, body.get("ok"));
            assertEquals(18, body.get("usernameLength"));
        } finally {
            longUser.stop();
        }
    }

    @Test
    void checkRejectsExactlyTenCharsAsBoundary() throws Exception {
        AgentExtensionHarness tenChars = AgentExtensionHarness.extension("config-ten-chars")
                .controller(ConfigExtension.class)
                .property("greeting", "Hello")
                .connection("username", "1234567890")   // exactly 10
                .start();
        try {
            MvcResult res = tenChars.mockMvc()
                    .perform(get(tenChars.urlFor("/check")))
                    .andReturn();

            assertEquals(400, res.getResponse().getStatus());
            Map<?, ?> body = MAPPER.readValue(res.getResponse().getContentAsString(), Map.class);
            assertEquals("Username must be longer than 10 characters (got 10)", body.get("error"));
        } finally {
            tenChars.stop();
        }
    }

    @Test
    void checkRejectsMissingUsernameWithLengthZero() throws Exception {
        AgentExtensionHarness noUser = AgentExtensionHarness.extension("config-check-no-user")
                .controller(ConfigExtension.class)
                .property("greeting", "Hello")
                .start();
        try {
            MvcResult res = noUser.mockMvc()
                    .perform(get(noUser.urlFor("/check")))
                    .andReturn();

            assertEquals(400, res.getResponse().getStatus());
            Map<?, ?> body = MAPPER.readValue(res.getResponse().getContentAsString(), Map.class);
            assertEquals("Username must be longer than 10 characters (got 0)", body.get("error"));
        } finally {
            noUser.stop();
        }
    }
}
