package ankka.javasdk.component;

/**
 * The service that acted for a person, beside the person's attribution (feature 073): which
 * service, by its project and name, the leave it acted under, and the reference it gave when it
 * asked for that leave.
 */
public record ActingAttribution(String project, String service, String leave, String reference) {}
