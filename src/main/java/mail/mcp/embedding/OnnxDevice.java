package mail.mcp.embedding;

import java.util.Locale;

/** ONNX Runtime execution device: {@code auto}, {@code cpu}, {@code cuda} or {@code cuda:<id>}. */
public record OnnxDevice(Mode mode, int deviceId) {
    public static final String DEFAULT_SPEC = "auto";

    public enum Mode { CPU, CUDA, AUTO }

    public static final OnnxDevice AUTO = new OnnxDevice(Mode.AUTO, 0);
    public static final OnnxDevice CPU = new OnnxDevice(Mode.CPU, 0);

    public static OnnxDevice parse(String spec) {
        if (spec == null) { return AUTO; }
        if (spec.isBlank()) { throw invalid(spec); }
        String normalized = spec.strip().toLowerCase(Locale.ROOT);
        if (normalized.equals("auto")) { return AUTO; }
        if (normalized.equals("cpu")) { return CPU; }
        if (normalized.equals("cuda")) { return new OnnxDevice(Mode.CUDA, 0); }
        if (normalized.startsWith("cuda:")) {
            String text = normalized.substring("cuda:".length());
            if (!text.isEmpty() && text.chars().allMatch(Character::isDigit)) {
                try {
                    int id = Integer.parseInt(text);
                    if (id >= 0) { return new OnnxDevice(Mode.CUDA, id); }
                } catch (NumberFormatException ignored) {
                    // handled below
                }
            }
        }
        throw invalid(spec);
    }

    private static IllegalArgumentException invalid(String spec) {
        return new IllegalArgumentException("Unsupported ONNX device '" + spec + "': use auto, cpu, cuda or cuda:<id>");
    }

    public String canonical() {
        return switch (mode) {
            case CPU -> "cpu";
            case AUTO -> "auto";
            case CUDA -> deviceId == 0 ? "cuda" : "cuda:" + deviceId;
        };
    }
}
