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
      .fetchBlog(blog, range2021)
      .map(result => assert(result.exists((_, articles) => articles.nonEmpty)))
  }

  test(
    "fetchArticles - articles for all bloggers in a given date range"
      .tag(IntegrationTest)
  ) {
    val testConfigPath = getClass.getResource("/test-config.json").getPath
    Feeds
      .fetchArticles(range2021, Some(testConfigPath))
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

  test("toArticle - an in-range entry mentioning Scala becomes an article") {
    val article = Feeds.toArticle(blog, entry(), range2021)
    assertEquals(article.map(_.title), Some("Scala 3 tips"))
    assertEquals(article.map(_.author), Some("Salar Rahmanian"))
  }

  test("toArticle - Scala may appear in the title, description or categories") {
    assert(Feeds.toArticle(blog, entry(title = "Build tips", description = "Using sbt"), range2021).isDefined)
    assert(Feeds.toArticle(blog, entry(title = "Build tips", categories = List("Scala")), range2021).isDefined)
    assert(Feeds.toArticle(blog, entry(title = "Rust tips"), range2021).isEmpty)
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
    val article = Feeds.toArticle(blog, entry(link = "/posts/tips/"), range2021)
    assertEquals(
      article.flatMap(_.url).map(_.renderString),
      Some(blog.url.resolve("/posts/tips/").toString)
    )
  }

  test("toArticle - an Atom entry with only an updated date is dated by it") {
    val e = entry(published = null)
    e.setUpdatedDate(inRange)
    assertEquals(
      Feeds.toArticle(blog, e, range2021).map(_.publishedDate),
      Some(inRange)
    )
  }

  test("toArticle - entries outside the range or missing fields are skipped") {
    val outside = DateRange.parse("2022-01-01", "2022-01-02").toOption.get.start
    assert(Feeds.toArticle(blog, entry(published = outside), range2021).isEmpty)
    assert(Feeds.toArticle(blog, entry(link = null), range2021).isEmpty)
    assert(Feeds.toArticle(blog, entry(title = null), range2021).isEmpty)
    assert(Feeds.toArticle(blog, entry(published = null), range2021).isEmpty)
  }

  test("toArticle - skipped blogs are excluded and the entry's author is used") {
    assert(
      Feeds
        .toArticle(blog, entry(link = "https://petr-zapletal.medium.com/x"), range2021)
        .isEmpty
    )
    assertEquals(
      Feeds.toArticle(blog, entry(author = "Jane"), range2021).map(_.author),
      Some("Jane")
    )
    assertEquals(
      Feeds.toArticle(blog, entry(author = "unknown"), range2021).map(_.author),
      Some("Salar Rahmanian")
    )
  }

  test("toArticle - Scala may appear in the body, as a whole word") {
    def kept(body: String) = Feeds
      .toArticle(blog, entry(title = "MongoDB", body = Some(body)), range2021)
      .isDefined
    assert(kept("<p>I picked mongo4cats, a Scala library.</p>"))
    assert(kept("<p>Built with <b>sbt</b>.</p>"))
    assert(!kept("<p>A scalable service that scales.</p>"))
  }

  test("toArticle - Scala only in the body's markup doesn't count") {
    assert(
      Feeds
        .toArticle(
          blog,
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
      Feeds.readEntry(blog, entry(title = "Rust tips"), range2021),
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
}
