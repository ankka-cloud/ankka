package ankka.runtime.leaves

/** What the control plane and the desk both say of a leave, in the same words. */
private[ankka] object LeaveWords:
  val NotOpen: String     = "no leave request is open to you under that code"
  val NoSuchLeave: String = "no such leave"

  /** Whether a 404 is an answer about a leave, and not of a control plane that has no leaves. */
  def known(said: String): Boolean = said == NotOpen || said == NoSuchLeave
