package org.llm4s.ragbox.config

import com.typesafe.config.{ConfigException, ConfigFactory}
import org.llm4s.ragbox.testkit.TestFixtures
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.jdk.CollectionConverters._

class QueryLogConfigSpec extends AnyFlatSpec with Matchers {

  /** application.conf's `query-log` section with QUERY_LOG_RETENTION_DAYS set to `value`. */
  private def retention(value: Option[String]): Option[Int] =
    AppConfig.parseConfig(
      ConfigFactory.parseResources("application.conf")
        .withFallback(ConfigFactory.parseMap(value.map("QUERY_LOG_RETENTION_DAYS" -> _).toMap.asJava))
        .resolve()
    ).queryLog.retentionDays

  "QUERY_LOG_RETENTION_DAYS" should "be off unless set" in {
    retention(None) shouldBe None
    retention(Some("")) shouldBe None
    retention(Some("30")) shouldBe Some(30)
  }

  it should "refuse a value that is not a number, instead of keeping entries forever" in {
    a[ConfigException] should be thrownBy retention(Some("a month"))
  }

  it should "fail validation below 1" in {
    def errors(days: Int) =
      TestFixtures.testAppConfig.copy(queryLog = QueryLogConfig(Some(days))).validate().filter(_.contains("QUERY_LOG_RETENTION_DAYS"))
    errors(0) should have size 1
    errors(-1) should have size 1
    errors(1) shouldBe empty
  }
}
