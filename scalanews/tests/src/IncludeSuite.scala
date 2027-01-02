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

import cats.effect.{ExitCode, IO, Ref, Resource}
import cats.syntax.all.*
import com.softinio.verdict4s.algebra.Probability
import fs2.io.file.{Files, Path}
import munit.CatsEffectSuite
import org.http4s.Uri

import java.time.LocalDate

import com.softinio.scalanews.algebra.{Article, ArticleSummary, NewsItem}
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

class IncludeSuite extends CatsEffectSuite {
  private def p(d: Double) = Probability.either(d).toOption.get

  private def url(title: String) =
    Uri.unsafeFromString(s"https://example.com/${title.replace(' ', '-')}")

  private def article(title: String) = Article(
    title,
    s"All about $title.",
    Some(url(title)),
    "Author",
    new java.util.Date(1_797_000_000_000L)
  )

  private val release = StoredRelevance(p(0.98), p(0.91), p(0.02), "fake-jev")
  private val releaseChecks =
    CheckResults(true, Some(true), Some(false), Some(true))

  private def summaryOf(title: String) =
    ArticleSummary.from(s"Summary of $title.").get

  /** A site with an edition of one article, and a temporary database. */
  private final case class Site(index: Path, db: String, calls: Ref[IO, Int]) {
    val page: IO[String] = Files[IO].readUtf8(index).compile.string

    val stored: IO[(List[ArticleRow], List[ManualInclusion])] =
      Database.connect(db, Database.tables).use(conn =>
        (
          ArticleRepository.findAll(conn).compile.toList,
          ManualInclusionRepository.findAll(conn)
        ).tupled
      )

    /** Stores an article jev judged to be just a release announcement. */
    def storeRejected(title: String): IO[Unit] =
      Database.connect(db, Database.tables).use(conn =>
        ArticleRepository.insert(conn, article(title)) >>
          ArticleRepository.findAll(conn).compile.lastOrError.flatMap(row =>
            ArticleRepository.saveRelevance(conn, row.id, release)
          )
      ).void

    private def services(jevFails: Boolean) = Services(
      feeds = (_, _) => IO.raiseError(new AssertionError("feeds ingested")),
      relevance = Resource.pure(_ =>
        calls.update(_ + 1) >>
          (if (jevFails) IO.raiseError(new RuntimeException("timed out"))
           else IO.pure(release))
      ),
      summariser = Resource.pure(new Summariser {
        val model = "fake-claude"
        def summarise(a: Article) = calls
          .update(_ + 1)
          .as(ArticleSummariser.Summarisation.Summarised(summaryOf(a.title)))
      })
    )

    /** Runs `include`, answering its questions with `answers` in order. */
    def include(
        titles: List[String],
        answers: List[String] = Nil,
        yes: Boolean = false,
        reason: Option[String] = None,
        inFeeds: Map[String, Boolean] = Map.empty,
        jevFails: Boolean = false
    ): IO[ExitCode] =
      Ref.of[IO, List[String]](answers).flatMap(left =>
        Include.run(
          titles.map(url),
          db,
          reason,
          yes,
          services(jevFails),
          wanted =>
            IO.pure(inFeeds.collectFirst {
              case (title, mentionsScala) if url(title) == wanted =>
                Feeds.FoundPost(article(title), url(title).renderString, mentionsScala)
            }),
          index,
          _ =>
            left.modify {
              case answer :: rest => (rest, Some(answer))
              case Nil            => (Nil, None)
            }
        )
      )
  }

  private def site(test: Site => IO[Unit]): IO[Unit] =
    Files[IO].tempDirectory.use { dir =>
      val index = dir / "index.md"
      for {
        calls <- Ref.of[IO, Int](0)
        page <- NewsletterPage.generateNews(
          List(NewsItem(article("Scala tips"), Some(summaryOf("Scala tips"))))
        )
        _ <- TextFiles.write(
          index,
          page.replace("# Scala News\n", "# Scala News - December 31, 2026\n")
        )
        _ <- test(Site(index, (dir / "test.db").toString, calls))
      } yield ()
    }

  test("run - includes an article jev rejected, reusing its verdict") {
    site { site =>
      for {
        _ <- site.storeRejected("sbt 9 released")
        _ <- site.include(List("sbt 9 released"), List("y", "A major release"))
        page <- site.page
        (rows, inclusions) <- site.stored
        calls <- site.calls.get
      } yield {
        assert(page.contains("Summary of sbt 9 released."), page)
        assert(page.contains("Summary of Scala tips."), page)
        assertEquals(calls, 1, "only the summary is new")
        assertEquals(rows.flatMap(_.storedRelevance), List(release))
        assertEquals(
          rows.flatMap(_.storedSummary),
          List(
            StoredSummary.Summarised(summaryOf("sbt 9 released"), "fake-claude")
          )
        )
        assertEquals(
          inclusions,
          List(
            ManualInclusion(
              rows.head.id,
              LocalDate.of(2026, 12, 31),
              releaseChecks,
              Some("A major release")
            )
          )
        )
      }
    }
  }

  test("run - stores a post the keyword filter left out, from the feeds") {
    site { site =>
      for {
        _ <- site.include(
          List("MongoDB"),
          List("yes", ""),
          inFeeds = Map("MongoDB" -> false)
        )
        page <- site.page
        (rows, inclusions) <- site.stored
      } yield {
        assert(page.contains("Summary of MongoDB."), page)
        assertEquals(rows.map(_.title), List("MongoDB"))
        assertEquals(rows.flatMap(_.storedRelevance), List(release))
        assertEquals(
          inclusions.map(i => (i.articleId, i.checks, i.reason)),
          List((rows.head.id, releaseChecks.copy(mentionsScala = false), None))
        )
      }
    }
  }

  test("run - changes nothing when turned down or there's no answer") {
    List(List("n"), List(""), Nil).traverse_ { answers =>
      site { site =>
        for {
          before <- site.page
          _ <- site.include(
            List("MongoDB"),
            answers,
            inFeeds = Map("MongoDB" -> false)
          )
          after <- site.page
          stored <- site.stored
        } yield {
          assertEquals(after, before)
          assertEquals(stored, (Nil, Nil))
        }
      }
    }
  }

  test("run - asks about each article separately") {
    site { site =>
      for {
        _ <- site.include(
          List("MongoDB", "Redis"),
          List("n", "y", "Good"),
          inFeeds = Map("MongoDB" -> true, "Redis" -> true)
        )
        page <- site.page
      } yield {
        assert(!page.contains("MongoDB"), page)
        assert(page.contains("Summary of Redis."), page)
      }
    }
  }

  test("run - --yes includes without asking") {
    site { site =>
      for {
        _ <- site.include(
          List("MongoDB"),
          yes = true,
          reason = Some("Worth reading"),
          inFeeds = Map("MongoDB" -> true)
        )
        (_, inclusions) <- site.stored
      } yield assertEquals(
        inclusions.flatMap(_.reason),
        List("Worth reading")
      )
    }
  }

  test("run - a failed jev check is recorded as unknown, not as a verdict") {
    site { site =>
      for {
        _ <- site.include(
          List("MongoDB"),
          yes = true,
          inFeeds = Map("MongoDB" -> true),
          jevFails = true
        )
        (rows, inclusions) <- site.stored
      } yield {
        assertEquals(rows.flatMap(_.storedRelevance), Nil)
        assertEquals(
          inclusions.map(_.checks),
          List(CheckResults(true, None, None, None))
        )
      }
    }
  }

  test("run - an article already in the edition isn't added again") {
    site { site =>
      for {
        before <- site.page
        _ <- site.include(List("Scala tips"), yes = true)
        after <- site.page
        calls <- site.calls.get
      } yield {
        assertEquals(after, before)
        assertEquals(calls, 0)
      }
    }
  }

  test("run - an unknown URL stops the run before any AI calls") {
    site { site =>
      for {
        before <- site.page
        result <- site
          .include(
            List("MongoDB", "Missing"),
            yes = true,
            inFeeds = Map("MongoDB" -> true)
          )
          .attempt
        after <- site.page
        calls <- site.calls.get
      } yield {
        assert(result.left.exists(_.isInstanceOf[UserError]), result)
        assertEquals(after, before)
        assertEquals(calls, 0)
      }
    }
  }
}
