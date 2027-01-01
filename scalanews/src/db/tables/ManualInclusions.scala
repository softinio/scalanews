/*
 * Copyright 2027 Salar Rahmanian
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.softinio.scalanews.db.tables

import com.softinio.duck4s.DuckDBConnection
import com.softinio.duck4s.algebra.{DuckDBError, DuckDBResultSet}
import com.softinio.duck4s.effect.DuckDBIO
import com.softinio.scalanews.db.{RowsAffected, TableSchema}
import cats.effect.{IO, Resource}
import cats.syntax.all.*

import java.time.LocalDate
import java.util.UUID

/** Which checks an article passed when it was included by hand. jev's are
  * `None` when it couldn't be asked.
  */
final case class CheckResults(
    mentionsScala: Boolean,
    aboutScala: Option[Boolean],
    notAnnouncement: Option[Boolean],
    notPromotional: Option[Boolean]
)

/** An article added to an edition by hand, and why, if a reason was given. */
final case class ManualInclusion(
    articleId: UUID,
    editionDate: LocalDate,
    checks: CheckResults,
    reason: Option[String]
)

/** Kept apart from `articles`, whose jev answers stay as jev gave them. No
  * foreign key on `article_id`: DuckDB then rejects some updates of the article
  * it points to.
  */
object ManualInclusionSchema extends TableSchema:
  val createDdl =
    """|CREATE TABLE IF NOT EXISTS manual_inclusions (
       |  article_id              UUID      PRIMARY KEY,
       |  edition_date            DATE      NOT NULL,
       |  passed_mentions_scala   BOOLEAN   NOT NULL,
       |  passed_about_scala      BOOLEAN,
       |  passed_not_announcement BOOLEAN,
       |  passed_not_promotional  BOOLEAN,
       |  reason                  VARCHAR,
       |  included_at             TIMESTAMP NOT NULL DEFAULT now()
       |)""".stripMargin

object ManualInclusionRepository:

  private val saveSql =
    "INSERT OR REPLACE INTO manual_inclusions (article_id, edition_date, passed_mentions_scala, passed_about_scala, passed_not_announcement, passed_not_promotional, reason, included_at) VALUES (?, CAST(? AS DATE), ?, ?, ?, ?, ?, now())"

  private val selectAllSql =
    "SELECT article_id, CAST(edition_date AS VARCHAR) AS edition_date, passed_mentions_scala, passed_about_scala, passed_not_announcement, passed_not_promotional, reason FROM manual_inclusions ORDER BY included_at"

  private def orRaise[A](result: Either[DuckDBError, A]): IO[A] =
    IO.fromEither(result.left.map(e => new RuntimeException(e.toString)))

  /** Stores an inclusion, replacing any earlier one of the same article. */
  def save(
      conn: DuckDBConnection,
      inclusion: ManualInclusion
  ): IO[RowsAffected] =
    Resource
      .fromAutoCloseable(IO.defer(orRaise(conn.prepareStatement(saveSql))))
      .use { stmt =>
        def setOptional(index: Int, value: Option[Boolean]) =
          value.fold(stmt.setNull(index, java.sql.Types.BOOLEAN).void)(
            stmt.setBoolean(index, _).void
          )
        val checks = inclusion.checks
        IO.blocking(
          for
            _ <- stmt.setObject(1, inclusion.articleId)
            _ <- stmt.setString(2, inclusion.editionDate.toString)
            _ <- stmt.setBoolean(3, checks.mentionsScala)
            _ <- setOptional(4, checks.aboutScala)
            _ <- setOptional(5, checks.notAnnouncement)
            _ <- setOptional(6, checks.notPromotional)
            _ <- inclusion.reason.fold(
              stmt.setNull(7, java.sql.Types.VARCHAR).void
            )(stmt.setString(7, _).void)
            rows <- stmt.executeUpdate()
          yield rows
        ).flatMap(orRaise)
      }

  def findAll(conn: DuckDBConnection): IO[List[ManualInclusion]] =
    DuckDBIO.stream(conn, selectAllSql)(rowMapper).compile.toList

  private def rowMapper(rs: DuckDBResultSet): ManualInclusion =
    def optional(column: String): Option[Boolean] =
      Option(rs.getObject(column)).collect { case b: java.lang.Boolean => b }
    ManualInclusion(
      articleId = rs.getObject("article_id").asInstanceOf[UUID],
      editionDate = LocalDate.parse(rs.getString("edition_date")),
      checks = CheckResults(
        mentionsScala = rs.getBoolean("passed_mentions_scala"),
        aboutScala = optional("passed_about_scala"),
        notAnnouncement = optional("passed_not_announcement"),
        notPromotional = optional("passed_not_promotional")
      ),
      reason = Option(rs.getString("reason"))
    )

end ManualInclusionRepository
