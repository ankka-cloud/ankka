package ankka.javasdk.leaves;

import java.util.Objects;

/**
 * A service, by the project it is in and its name there: what a leave that allows changes names
 * (feature 074). Naming one says nothing of whether it exists.
 */
public record ServiceRef(String project, String name) {

  public ServiceRef {
    Objects.requireNonNull(project, "project");
    Objects.requireNonNull(name, "name");
  }

  public static ServiceRef of(String project, String name) {
    return new ServiceRef(project, name);
  }

  /** {@code <project>/<name>}. */
  @Override
  public String toString() {
    return project + "/" + name;
  }
}
