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

package com.softinio.scalanews

import cats.effect.*
import cats.syntax.all.*
import com.softinio.duck4s.DuckDBConnection
import fs2.io.file.{Files, Path}
import org.http4s.Uri

import java.sql.Timestamp
import java.time.{LocalDate, ZoneId}
import java.util.UUID

import com.softinio.scalanews.algebra.{ArticleSummary, NewsItem}
import com.softinio.scalanews.db.Database
import com.softinio.scalanews.db.tables.{
  ArticleRepository,
  ArticleRow,
  CheckResults,
  ManualInclusion,
  ManualInclusionRepository,
  StoredRelevance,
  StoredSummary
}

/** `include`: adding articles to the current edition by hand, whatever the
  * checks say.
  */
object Include {

  /** An article to include. When it isn't `stored` yet, its row's id is only a
    * placeholder: the database assigns one.
    */
  private final case class Candidate(
      row: ArticleRow,
      stored: Boolean,
      mentionsScala: Boolean
  )

  /** What jev and Claude made of a candidate. `relevance` is `None` when jev
    * couldn't be asked, `storedSummary` when there's nothing to store.
    */
  private final case class Assessment(
      relevance: Option[StoredRelevance],
      storedSummary: Option[StoredSummary],
      summary: Option[ArticleSummary]
  )

  /** Runs every check on each article, shows which pass and fail, and asks
    * before adding it to the current edition (`index`), unless `yes`. Included
    * articles are stored with their results, the checks they passed and the
    * reason, if given, so later runs keep them. Nothing is changed for an
    * article that's turned down.
    */
  def run(
      urls: List[Uri],
      dbPath: String,
      reason: Option[String],
      yes: Boolean,
      services: Services = Services.live,
      find: Uri => IO[Option[Feeds.FoundPost]] = Feeds.find(_),
      index: Path = FileHandler.indexFilePath,
      ask: String => IO[Option[String]] = Output.ask
  ): IO[ExitCode] =
    for {
      edition <- currentEdition(index)
      _ <- Database.connect(dbPath, Database.tables).use { conn =>
        for {
          page <- readPage(index)
          (present, missing) = distinctUrls(urls)
            .partition(NewsletterPage.linksTo(page, _))
          _ <- present
            .traverse_(url => Output.info(s"Already in the edition: $url"))
          // All of them are found first, so a wrong URL costs no AI calls.
          candidates <- findCandidates(conn, missing, find)
          _ <- candidates.traverse_(candidate =>
            for {
              assessment <- assess(candidate, services)
              _ <- Output.info(report(candidate, assessment))
              confirmed <-
                if (yes) IO.pure(true) else confirm(ask, edition)
              _ <-
                if (confirmed)
                  reasonFor(reason, yes, ask)
                    .flatMap(save(conn, candidate, assessment, edition, _)) >>
                    addToPage(index, candidate, assessment)
                else Output.info("Not included; nothing changed")
            } yield ()
          )
        } yield ()
      }
    } yield ExitCode.Success

  private def readPage(index: Path): IO[String] =
    Files[IO].readUtf8(index).compile.string

  /** The current edition's date, checking that articles can be added to it. */
  private def currentEdition(index: Path): IO[LocalDate] =
    for {
      exists <- Files[IO].exists(index)
      _ <- IO
        .raiseError(new UserError(s"no current edition: $index not found"))
        .unlessA(exists)
      date <- FileHandler
        .editionDate(index)
        .flatMap(
          IO.fromOption(_)(
            new UserError(
              s"no dated \"# Scala News - <date>\" heading in $index"
            )
          )
        )
      page <- readPage(index)
      _ <- IO
        .raiseError(new UserError(s"$index has no article cards to add to"))
        .unlessA(NewsletterPage.hasCards(page))
    } yield date

  private def distinctUrls(urls: List[Uri]): List[Uri] =
    urls.foldLeft(List.empty[Uri])((seen, url) =>
      if (seen.exists(ArticleUrl.same(_, url))) seen else seen :+ url
    )

  /** The articles from the database, or from the feeds if they aren't stored.
    */
  private def findCandidates(
      conn: DuckDBConnection,
      urls: List[Uri],
      find: Uri => IO[Option[Feeds.FoundPost]]
  ): IO[List[Candidate]] =
    for {
      rows <- ArticleRepository.findAll(conn).compile.toList
      earlier <- ManualInclusionRepository.findAll(conn)
      candidates <- urls.traverse { url =>
        rows.find(row =>
          row.toArticle.url.exists(ArticleUrl.same(_, url))
        ) match {
          case Some(row) =>
            // Only articles that mention Scala are ingested, so one that
            // doesn't was included by hand before.
            val mentionsScala = earlier
              .find(_.articleId == row.id)
              .forall(_.checks.mentionsScala)
            IO.pure(Candidate(row, stored = true, mentionsScala))
          case None =>
            Output.info(s"Looking for $url in the feeds") >>
              find(url)
                .flatMap(
                  IO.fromOption(_)(
                    new UserError(
                      s"$url isn't in the database or in any blogger's feed (feeds usually only have the latest posts)"
                    )
                  )
                )
                .map(found =>
                  Candidate(
                    newRow(found),
                    stored = false,
                    found.mentionsScala
                  )
                )
        }
      }
    } yield candidates

  private def newRow(found: Feeds.FoundPost): ArticleRow = {
    val article = found.article
    ArticleRow(
      id = new UUID(0, 0),
      title = article.title,
      content = article.content,
      url = article.url.map(_.renderString),
      author = article.author,
      publishedDate = article.publishedDate,
      createdAt = new Timestamp(article.publishedDate.getTime)
    )
  }

  /** jev's verdict and Claude's summary, reusing stored ones. */
  private def assess(
      candidate: Candidate,
      services: Services
  ): IO[Assessment] = {
    val row = candidate.row
    for {
      relevance <- row.storedRelevance match {
        case None =>
          services.relevance.use(Relevance.check(_, row)).flatMap {
            case Right(verdict) => IO.pure(Some(verdict))
            case Left(error)    =>
              Output
                .warn(
                  s"Relevance check failed for '${row.title}': ${error.getMessage}"
                )
                .as(None)
          }
        case stored => IO.pure(stored)
      }
      (storedSummary, summary) <- row.storedSummary match {
        case Some(stored) =>
          IO.pure((Some(stored), Summaries.summaryOf(stored)))
        case None =>
          services.summariser.use { summariser =>
            for {
              outcome <- summariser.summarise(row.toArticle)
              summary <- Summaries.summaryFor(row.toArticle, outcome)
            } yield (Summaries.storedFor(outcome, summariser.model), summary)
          }
      }
    } yield Assessment(relevance, storedSummary, summary)
  }

  private def checkResults(
      candidate: Candidate,
      assessment: Assessment
  ): CheckResults = {
    val verdict = assessment.relevance.map(Relevance.checks)
    CheckResults(
      candidate.mentionsScala,
      verdict.map(_.aboutScala),
      verdict.map(_.notAnnouncement),
      verdict.map(_.notPromotional)
    )
  }

  private def report(candidate: Candidate, assessment: Assessment): String = {
    val row = candidate.row
    val checks = checkResults(candidate, assessment)
    val published = row.publishedDate.toInstant
      .atZone(ZoneId.systemDefault)
      .toLocalDate
      .format(FileHandler.headerDateFormat)

    def line(passed: Option[Boolean], check: String, detail: String) =
      s"  ${passed.fold("????")(if (_) "PASS" else "FAIL")}  $check$detail"
    def score(p: StoredRelevance => Double, needs: String) =
      assessment.relevance.fold(" (jev couldn't be asked)")(stored =>
        f" ${p(stored)}%.2f (needs $needs)"
      )
    def limit(threshold: Double) = f"$threshold%.2f"

    List(
      "",
      s"'${row.title}' by ${row.author}, $published",
      s"  ${row.url.getOrElse("")}",
      line(Some(checks.mentionsScala), "mentions Scala or sbt", ""),
      line(
        checks.aboutScala,
        "about Scala:",
        score(
          _.aboutScala.value,
          s"at least ${limit(Relevance.aboutScalaThreshold)}"
        )
      ),
      line(
        checks.notAnnouncement,
        "more than a release announcement:",
        score(
          _.announcement.value,
          s"under ${limit(Relevance.announcementThreshold)}"
        )
      ),
      line(
        checks.notPromotional,
        "not sales or recruitment:",
        score(
          _.promotional.value,
          s"under ${limit(Relevance.promotionalThreshold)}"
        )
      ),
      s"  Summary: ${assessment.summary.fold("none")(_.value)}"
    ).mkString("\n")
  }

  private def confirm(
      ask: String => IO[Option[String]],
      edition: LocalDate
  ): IO[Boolean] =
    ask(
      s"Include it in the ${edition.format(FileHandler.headerDateFormat)} edition? [y/N] "
    ).map(_.exists(answer => Set("y", "yes")(answer.toLowerCase)))

  private def reasonFor(
      reason: Option[String],
      yes: Boolean,
      ask: String => IO[Option[String]]
  ): IO[Option[String]] =
    (if (reason.isDefined || yes) IO.pure(reason)
     else ask("Why? (optional, Enter to skip) "))
      .map(_.map(_.trim).filter(_.nonEmpty))

  private def save(
      conn: DuckDBConnection,
      candidate: Candidate,
      assessment: Assessment,
      edition: LocalDate,
      reason: Option[String]
  ): IO[Unit] = {
    val row = candidate.row
    for {
      id <-
        if (candidate.stored) IO.pure(row.id)
        else
          ArticleRepository.insert(conn, row.toArticle) >>
            ArticleRepository
              .findAll(conn)
              .find(_.url == row.url)
              .compile
              .lastOrError
              .map(_.id)
      _ <- assessment.relevance
        .filterNot(row.storedRelevance.contains)
        .traverse_(ArticleRepository.saveRelevance(conn, id, _))
      _ <- assessment.storedSummary
        .filterNot(row.storedSummary.contains)
        .traverse_(ArticleRepository.saveSummary(conn, id, _))
      _ <- ManualInclusionRepository.save(
        conn,
        ManualInclusion(
          id,
          edition,
          checkResults(candidate, assessment),
          reason
        )
      )
    } yield ()
  }

  private def addToPage(
      index: Path,
      candidate: Candidate,
      assessment: Assessment
  ): IO[Unit] = {
    val article = candidate.row.toArticle
    for {
      page <- readPage(index)
      updated <- IO.fromOption(
        NewsletterPage.addCard(page, NewsItem(article, assessment.summary))
      )(new UserError(s"$index has no article cards to add to"))
      _ <- TextFiles.write(index, updated)
      _ <- Output.info(s"Added '${article.title}' to $index")
    } yield ()
  }
}
