/*
 * Copyright 2024 Salar Rahmanian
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
import com.softinio.scalanews.algebra.{Article, ArticleSummary, Blog, DateRange}
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import com.rometools.rome.feed.synd.{
  SyndCategoryImpl,
  SyndContentImpl,
  SyndEntry,
  SyndEntryImpl
}
import scala.jdk.CollectionConverters.*
import com.softinio.scalanews.db.Database
import com.softinio.scalanews.db.tables.{StoredRelevance, StoredSummary}
import com.softinio.scalanews.db.tables.{ArticleRepository, ArticleSchema}
import munit.CatsEffectSuite

import java.net.URI
import java.nio.file.Files as JFiles
import java.text.SimpleDateFormat

import com.softinio.scalanews.TestTags.*

class FeedsSuite extends CatsEffectSuite {
  private val range2021 = DateRange.parse("2021-01-01", "2021-12-31").toOption.get

  private val noPages: org.http4s.Uri => IO[PostPage] =
    _ => IO.raiseError(new RuntimeException("HTTP 403"))

  private val blog = Blog(
    "Salar Rahmanian",
    new URI("https://www.softinio.com"),
    new URI("https://www.softinio.com/index.xml")
  )

  test(
    "fetchBlog - articles for a blogger in a given date range"
      .tag(IntegrationTest)
  ) {
    Feeds
      .fetchBlog(blog, range2021, stored = Set.empty, readPage = noPages)
      .map(result => assert(result.exists((_, articles) => articles.nonEmpty)))
  }

  test(
    "fetchArticles - articles for all bloggers in a given date range"
      .tag(IntegrationTest)
  ) {
    val testConfigPath = getClass.getResource("/test-config.json").getPath
    Feeds
      .fetchArticles(range2021, configFilePath = Some(testConfigPath))
      .map { fetched =>
        assert(fetched.articles.nonEmpty)
        assertEquals(fetched.failedFeeds, Nil)
      }
  }

  private val inRange = new java.util.Date(
    DateRange.parse("2021-06-01", "2021-06-02").toOption.get.start.getTime
  )

  private def entry(
      title: String = "Scala 3 tips",
      link: String = "https://example.com/post",
      published: java.util.Date = inRange,
      description: String = "",
      categories: List[String] = Nil,
      author: String = "",
      body: Option[String] = None
  ): SyndEntry = {
    val e = new SyndEntryImpl()
    e.setTitle(title)
    e.setLink(link)
    e.setPublishedDate(published)
    val d = new SyndContentImpl()
    d.setValue(description)
    e.setDescription(d)
    e.setCategories(categories.map { name =>
      val c = new SyndCategoryImpl()
      c.setName(name)
      c: com.rometools.rome.feed.synd.SyndCategory
    }.asJava)
    e.setAuthor(author)
    body.foreach { html =>
      val c = new SyndContentImpl()
      c.setType("html")
      c.setValue(html)
      e.setContents(List[com.rometools.rome.feed.synd.SyndContent](c).asJava)
    }
    e
  }

  /** The entry's article, if it's in range and passes the keyword filter. */
  private def toArticle(entry: SyndEntry, range: DateRange): Option[Article] =
    Feeds
      .readEntry(blog, entry, range)
      .flatMap(Feeds.filterPost(blog, _).toOption)

  test("toArticle - an in-range entry mentioning Scala becomes an article") {
    val article = toArticle(entry(), range2021)
    assertEquals(article.map(_.title), Some("Scala 3 tips"))
    assertEquals(article.map(_.author), Some("Salar Rahmanian"))
  }

  test("toArticle - Scala may appear in the title, description or categories") {
    assert(toArticle(entry(title = "Build tips", description = "Using sbt"), range2021).isDefined)
    assert(toArticle(entry(title = "Build tips", categories = List("Scala")), range2021).isDefined)
    assert(toArticle(entry(title = "Rust tips"), range2021).isEmpty)
  }

  test("absoluteLink - resolves links relative to the blog") {
    val site = Blog(
      "A Developer's Experience",
      URI.create("https://blog.rhetoricalmusings.com"),
      URI.create("https://blog.rhetoricalmusings.com/index.xml")
    )
    assertEquals(
      Feeds.absoluteLink(site, "/posts/scala-kotlin/"),
      "https://blog.rhetoricalmusings.com/posts/scala-kotlin/"
    )
    assertEquals(
      Feeds.absoluteLink(site, "posts/scala-kotlin/"),
      "https://blog.rhetoricalmusings.com/posts/scala-kotlin/"
    )
    assertEquals(
      Feeds.absoluteLink(site, "https://example.com/post"),
      "https://example.com/post"
    )
  }

  test("toArticle - a relative link becomes a full URL") {
    val article = toArticle(entry(link = "/posts/tips/"), range2021)
    assertEquals(
      article.flatMap(_.url).map(_.renderString),
      Some(blog.url.resolve("/posts/tips/").toString)
    )
  }

  test("toArticle - an Atom entry with only an updated date is dated by it") {
    val e = entry(published = null)
    e.setUpdatedDate(inRange)
    assertEquals(
      toArticle(e, range2021).map(_.publishedDate),
      Some(inRange)
    )
  }

  test("toArticle - entries outside the range or missing fields are skipped") {
    val outside = DateRange.parse("2022-01-01", "2022-01-02").toOption.get.start
    assert(toArticle(entry(published = outside), range2021).isEmpty)
    assert(toArticle(entry(link = null), range2021).isEmpty)
    assert(toArticle(entry(title = null), range2021).isEmpty)
    assert(toArticle(entry(published = null), range2021).isEmpty)
  }

  test("toArticle - skipped blogs are excluded and the entry's author is used") {
    assert(
      toArticle(entry(link = "https://petr-zapletal.medium.com/x"), range2021)
        .isEmpty
    )
    assertEquals(
      toArticle(entry(author = "Jane"), range2021).map(_.author),
      Some("Jane")
    )
    assertEquals(
      toArticle(entry(author = "unknown"), range2021).map(_.author),
      Some("Salar Rahmanian")
    )
  }

  test("toArticle - Scala may appear in the body, as a whole word") {
    def kept(body: String) = toArticle(entry(title = "MongoDB", body = Some(body)), range2021)
      .isDefined
    assert(kept("<p>I picked mongo4cats, a Scala library.</p>"))
    assert(kept("<p>Built with <b>sbt</b>.</p>"))
    assert(!kept("<p>A scalable service that scales.</p>"))
  }

  test("toArticle - Scala only in the body's markup doesn't count") {
    assert(
      toArticle(
          entry(
            title = "MongoDB",
            body = Some("""<a class="scala" href="https://x.com/scala/">x</a>""")
          ),
          range2021
        )
        .isEmpty
    )
  }

  test("readEntry - a post that doesn't mention Scala is reported as skipped") {
    assertEquals(
      Feeds
        .readEntry(blog, entry(title = "Rust tips"), range2021)
        .map(Feeds.filterPost(blog, _)),
      Some(
        Left(
          Feeds.SkippedPost(
            "Rust tips",
            "https://example.com/post",
            "Salar Rahmanian"
          )
        )
      )
    )
    val outside = DateRange.parse("2022-01-01", "2022-01-02").toOption.get.start
    assertEquals(
      Feeds.readEntry(
        blog,
        entry(title = "Rust tips", published = outside),
        range2021
      ),
      None
    )
  }

  test("findEntry - finds a post by URL whether or not it mentions Scala") {
    val entries = List(
      entry(title = "Scala tips", link = "https://example.com/scala"),
      entry(title = "Rust tips", link = "https://example.com/rust/")
    )
    def find(url: String) =
      Feeds.findEntry(blog, entries, org.http4s.Uri.unsafeFromString(url))
    assertEquals(
      find("https://example.com/rust").map(f => (f.article.title, f.mentionsScala)),
      Some(("Rust tips", false))
    )
    assertEquals(find("https://example.com/scala").map(_.mentionsScala), Some(true))
    assertEquals(find("https://example.com/other"), None)
  }

  // -- Reading the pages of posts with only a short description --------------

  private val scalaPage =
    PostPage("It is a monad.", List("Scala"), hasScalaCode = true, mentionsInText = false)

  /** Filters one post, returning the pages read too. */
  private def filter(
      entry: SyndEntry,
      page: IO[PostPage],
      stored: Set[String] = Set.empty
  ): IO[(List[Feeds.SkippedPost], List[Article], List[String])] =
    for {
      read <- Ref[IO].of(List.empty[String])
      result <- Feeds.filterPosts(
        blog,
        Feeds.readEntry(blog, entry, range2021).toList,
        stored,
        url => read.update(url.renderString :: _) >> page
      )
      urls <- read.get
    } yield (result._1, result._2, urls)

  private val monadPost = entry(
    title = "The Writer Monad",
    description = "We are going to discuss the Writer monad."
  )

  test("filterPosts - a short post passes if its page is about Scala") {
    filter(monadPost, IO.pure(scalaPage)).map { (skipped, articles, read) =>
      assertEquals(skipped, Nil)
      assertEquals(read, List("https://example.com/post"))
      assertEquals(
        articles.map(_.content),
        List(
          "#### Tags: Scala\n\nWe are going to discuss the Writer monad.\n\nIt is a monad."
        )
      )
    }
  }

  test("filterPosts - a short post is skipped if its page isn't about Scala") {
    val page = PostPage("Vim.", Nil, hasScalaCode = false, mentionsInText = false)
    filter(monadPost, IO.pure(page)).map { (skipped, articles, _) =>
      assertEquals(skipped.map(_.title), List("The Writer Monad"))
      assertEquals(articles, Nil)
    }
  }

  test("filterPosts - a short post is skipped if its page can't be read") {
    filter(monadPost, IO.raiseError(new RuntimeException("HTTP 403"))).map {
      (skipped, articles, read) =>
        assertEquals(skipped.map(_.title), List("The Writer Monad"))
        assertEquals(articles, Nil)
        assertEquals(read.size, 1)
    }
  }

  test("filterPosts - pages are only read for short posts that don't pass") {
    val passes = entry(title = "Scala tips", description = "Short.")
    val long = entry(
      title = "Rust tips",
      body = Some(s"<p>${"Borrowing. " * Feeds.descriptionMaxChars}</p>")
    )
    for {
      (_, kept, readForPassing) <- filter(passes, IO.pure(scalaPage))
      (skipped, _, readForLong) <- filter(long, IO.pure(scalaPage))
    } yield {
      assertEquals(kept.map(_.title), List("Scala tips"))
      assertEquals(readForPassing, Nil)
      assertEquals(skipped.map(_.title), List("Rust tips"))
      assertEquals(readForLong, Nil)
    }
  }

  test("filterPosts - pages of stored posts aren't read again") {
    filter(
      monadPost,
      IO.pure(scalaPage),
      stored = Set("https://example.com/post")
    ).map { (skipped, articles, read) =>
      assertEquals(skipped, Nil)
      assertEquals(articles.map(_.title), List("The Writer Monad"))
      assertEquals(read, Nil)
    }
  }

  test("filterPosts - a description is measured without links and images") {
    val withImage = entry(
      title = "The Writer Monad",
      description =
        s"""A monad. <img src="data:image/png;base64,${"A" * 3000}">"""
    )
    filter(withImage, IO.pure(scalaPage)).map { (_, articles, read) =>
      assertEquals(read.size, 1)
      assertEquals(
        articles.map(_.content),
        List("#### Tags: Scala\n\nA monad.\n\nIt is a monad.")
      )
    }
  }

  test("readEntry - a link that isn't a valid URL is kept as it is") {
    val link = "https://example.com/rust tips"
    assertEquals(
      Feeds
        .readEntry(blog, entry(title = "Rust tips", link = link), range2021)
        .map(Feeds.filterPost(blog, _)),
      Some(Left(Feeds.SkippedPost("Rust tips", link, "Salar Rahmanian")))
    )
    assertEquals(
      Feeds.readEntry(
        blog,
        entry(link = "https://petr-zapletal.medium.com/scala tips"),
        range2021
      ),
      None
    )
  }

  /** An entry whose text can't be read. */
  private def broken(published: java.util.Date): SyndEntry = {
    val e = new SyndEntryImpl() {
      override def getContents =
        throw new IllegalStateException("bad content")
    }
    e.setTitle("Broken")
    e.setLink("https://example.com/broken")
    e.setPublishedDate(published)
    e
  }

  test("readEntries - an entry that can't be read doesn't stop the rest") {
    Feeds
      .readEntries(blog, List(broken(inRange), entry()), range2021)
      .map(posts => assertEquals(posts.map(_.article.title), List("Scala 3 tips")))
  }

  test("only the text of wanted entries is read") {
    val outside = DateRange.parse("2022-01-01", "2022-01-02").toOption.get.start
    assertEquals(Feeds.readEntry(blog, broken(outside), range2021), None)
    assertEquals(
      Feeds
        .findEntry(
          blog,
          List(broken(inRange), entry()),
          org.http4s.Uri.unsafeFromString("https://example.com/post")
        )
        .map(_.article.title),
      Some("Scala 3 tips")
    )
  }

  test("readEntry - an entry whose content has no value has no text") {
    val e = entry(body = Some(""))
    e.getContents.get(0).setValue(null)
    assertEquals(
      Feeds.readEntry(blog, e, range2021).map(_.article.content),
      Some("")
    )
  }

  test("filterPosts - the page is read when the feed cuts the post off") {
    val start = "Borrowing. " * Feeds.descriptionMaxChars
    for {
      cutOff <- List("...", "…", "[…]", "[...]").traverse(end =>
        filter(
          entry(title = "Monads", body = Some(s"<p>$start and then $end</p>")),
          IO.pure(scalaPage)
        )
      )
    } yield cutOff.foreach { (_, articles, read) =>
      assertEquals(read.size, 1)
      // The start is in the page too, so it isn't stored twice.
      assertEquals(
        articles.map(_.content),
        List("#### Tags: Scala\n\nIt is a monad.")
      )
    }
  }
}
