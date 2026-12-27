package ankka.javasdk.testkit.kinds.broken;

import ankka.javasdk.annotations.ChangesForPerson;
import ankka.javasdk.http.Acl;
import ankka.javasdk.mcp.McpEndpoint;

/** Marked as changing for a person, which no MCP endpoint may be (feature 074). */
@ChangesForPerson
public class ChangingTools extends McpEndpoint {
  @Override
  protected Acl acl() {
    return Acl.clientKeys();
  }
}
