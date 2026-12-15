package vn.realseasons;

public enum Season {
    SPRING("Mùa xuân"), SUMMER("Mùa hè"), AUTUMN("Mùa thu"), WINTER("Mùa đông");

    public final String label;

    Season(String label) { this.label = label; }

    public static Season parse(String s) {
        try { return valueOf(s.toUpperCase()); } catch (Exception e) { return null; }
    }
}
