package org.llm4s.ragbox.testkit

import cats.effect.{IO, Resource}
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import org.slf4j.LoggerFactory

import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters._

/** The formatted messages a class logs while the resource is open. */
final class LogCapture private (events: ConcurrentLinkedQueue[ILoggingEvent]) {
  def messages: IO[List[String]] = IO(events.asScala.toList.map(_.getFormattedMessage))
}

object LogCapture {
  def of(cls: Class[?]): Resource[IO, LogCapture] =
    Resource.make(IO {
      val logger = LoggerFactory.getLogger(cls).asInstanceOf[Logger]
      val events = new ConcurrentLinkedQueue[ILoggingEvent]
      val appender = new AppenderBase[ILoggingEvent] {
        override def append(event: ILoggingEvent): Unit = { events.add(event); () }
      }
      appender.setContext(logger.getLoggerContext)
      appender.start()
      logger.addAppender(appender)
      (logger, appender, events)
    }) { case (logger, appender, _) => IO { logger.detachAppender(appender); appender.stop() } }
      .map { case (_, _, events) => new LogCapture(events) }
}
