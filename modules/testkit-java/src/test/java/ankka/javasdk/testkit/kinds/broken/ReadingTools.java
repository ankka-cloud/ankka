package ankka.javasdk.testkit.kinds.broken;

import ankka.javasdk.annotations.OnlyReads;
import ankka.javasdk.http.Acl;
import ankka.javasdk.mcp.McpEndpoint;

/** Marked as only reading, which no MCP endpoint may be (feature 073). */
@OnlyReads
public class ReadingTools extends McpEndpoint {
  @Override
  protected Acl acl() {
    return Acl.clientKeys();
  }
}
