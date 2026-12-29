package ankka.controlplane.leaves

import ankka.core.{CommandError, ErrorCode}

import java.time.Duration
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.{ConcurrentHashMap, TimeUnit}

/**
 * One piece of work at a time for each key, on this node (feature 074). A service that sends many
 * reports at once then waits on itself, and does not hold every connection the journal needs. It
 * waits for `within` and is then told to come back, so what is waiting is bounded too.
 */
private[leaves] final class Turns(within: Duration):

  private val held = ConcurrentHashMap[String, ReentrantLock]()

  def taking[A](key: String)(work: => A): A =
    val turn = held.computeIfAbsent(key, _ => ReentrantLock())
    if !turn.tryLock(within.toMillis, TimeUnit.MILLISECONDS) then
      throw CommandError(s"what '$key' sent before is still being written", ErrorCode.Unavailable)
    try work
    finally turn.unlock()
