package dev.nuclr.plugin.core.panel.gdrive;

import java.io.IOException;
import java.util.Map;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** Google's JSON: unknown fields ignored, so a field Google adds never breaks the plugin. */
public final class Json {

	private static final ObjectMapper MAPPER = JsonMapper.builder()
			.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

	private Json() {
	}

	public static String write(Object value) {
		return MAPPER.writeValueAsString(value);
	}

	public static <T> T read(String json, Class<T> type) throws IOException {
		try {
			return MAPPER.readValue(json, type);
		} catch (RuntimeException e) {
			throw new IOException(e.getMessage(), e);
		}
	}

	/** The object in {@code json}, or an empty map when it is not one. */
	@SuppressWarnings("unchecked")
	public static Map<String, Object> map(String json) {
		if (json == null || json.isBlank()) {
			return Map.of();
		}
		try {
			Object value = MAPPER.readValue(json, Map.class);
			return value instanceof Map ? (Map<String, Object>) value : Map.of();
		} catch (RuntimeException e) {
			return Map.of();
		}
	}
}
