package ankka.controlplane.auth

import ankka.runtime.JournalRecord
import org.apache.pekko.NotUsed
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.persistence.Persistence
import org.apache.pekko.persistence.query.Offset
import org.apache.pekko.persistence.query.typed.EventEnvelope
import org.apache.pekko.persistence.r2dbc.query.scaladsl.R2dbcReadJournal
import org.apache.pekko.stream.RestartSettings
import org.apache.pekko.stream.scaladsl.{RestartSource, Source}
import org.slf4j.LoggerFactory

import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.duration.DurationInt
import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal

/**
 * One entity type's events as they are written, for an index every node keeps in memory
 * (`DeployTokenIndex`, `LeaveIndex`).
 *
 * The live query looks back over what it has read, for an event that became visible late, and what
 * it finds that way carries no event: only where to load one. A projection loads it; a bare stream
 * must, and one that reads `envelope.event` instead fails some seconds after the first event and
 * hears nothing more. An event may arrive twice, so what follows folds a repeat to the same state.
 *
 * A stream that fails is run again from the last offset it reached. An index that had stopped would
 * go on admitting what another node has since revoked.
 */
private[controlplane] object JournalFollower:

  private val log = LoggerFactory.getLogger("ankka.controlplane.journal-follower")

  def follow(journal: R2dbcReadJournal, entityType: String, from: Offset)(using
      system: ActorSystem[?]
  ): Source[EventEnvelope[JournalRecord], NotUsed] =
    given ExecutionContext = system.executionContext
    val reached            = AtomicReference(from)
    RestartSource.onFailuresWithBackoff(RestartSettings(1.second, 30.seconds, 0.2)) { () =>
      journal
        .eventsBySlices[JournalRecord](
          entityType,
          0,
          Persistence(system).numberOfSlices - 1,
          reached.get
        )
        .mapAsync(1)(envelope => loaded(journal, envelope).map(envelope.offset -> _))
        .map { (offset, envelope) =>
          reached.set(offset)
          envelope
        }
        .mapConcat(_.toList)
    }

  /** The envelope with its event, or nothing for one whose entity has since been removed. */
  private def loaded(journal: R2dbcReadJournal, envelope: EventEnvelope[JournalRecord])(using
      ExecutionContext
  ): Future[Option[EventEnvelope[JournalRecord]]] =
    if envelope.eventOption.isDefined then Future.successful(Some(envelope))
    else
      journal
        .loadEnvelope[JournalRecord](envelope.persistenceId, envelope.sequenceNr)
        .map(Some(_))
        .recover {
          case _: NoSuchElementException => None
          case NonFatal(failure)         =>
            log.warn("could not load an event the live query looked back at", failure)
            throw failure
        }
