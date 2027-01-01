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

import java.util.Date
import cats.effect.*
import cats.syntax.all.*
import com.rometools.rome.feed.synd.{SyndContent, SyndEntry}

import scala.jdk.CollectionConverters.*
import org.http4s.Uri

import com.softinio.scalanews.algebra.{Article, Blog, DateRange}

/** Fetching the bloggers' RSS feeds and turning Scala-related entries into
  * articles.
  */
object Feeds {
  private val blogsToSkipByUrl = List(
    "petr-zapletal.medium.com",
    "sudarshankasar.medium.com"
  )

  /** An entry counts as about Scala when one of these appears in its title,
    * description or categories.
    */
  private val scalaKeywords = List("scala", "sbt")

  /** In an entry's body they only count as whole words, since longer text often
    * has words such as "scalable".
    */
  private val scalaWord = """(?i)\b(?:scala|sbt)\b""".r

  // Rome returns null for missing fields; read them as options instead.
  extension (entry: SyndEntry) {
    private def titleOpt: Option[String] = Option(entry.getTitle)
    private def linkOpt: Option[String] = Option(entry.getLink)
    // Atom entries may only have <updated> (e.g. scala-lang.org's feed).
    private[scalanews] def publishedOpt: Option[Date] =
      Option(entry.getPublishedDate).orElse(Option(entry.getUpdatedDate))
    private def descriptionText: Option[String] =
      Option(entry.getDescription).flatMap(d => Option(d.getValue))
    private def categoryNames: List[String] =
      Option(entry.getCategories).toList
        .flatMap(_.asScala)
        .flatMap(c => Option(c.getName))
    private def authorOpt: Option[String] =
      Option(entry.getAuthor)
        .filter(_.nonEmpty)
        .filter(_.toLowerCase != "unknown")
  }

  private def mentionsScala(entry: SyndEntry): Boolean =
    (entry.categoryNames ++ entry.titleOpt ++ entry.descriptionText).exists(
      text => scalaKeywords.exists(text.toLowerCase.contains)
    ) || entryContent(entry)
      .flatMap(body => Option(body.getValue))
      // Only the text: links and class names in the markup don't count.
      .map(_.replaceAll("<[^>]*>", " "))
      .exists(scalaWord.findFirstIn(_).isDefined)

  // Many feeds (plain RSS) only carry a <description> summary, not full
  // <content>; fall back to it so the article isn't stored empty.
  private def entryContent(entry: SyndEntry): List[SyndContent] =
    entry.getContents.asScala.toList match {
      case Nil      => Option(entry.getDescription).toList
      case contents => contents
    }

  /** The entry's link as a full URL: some feeds give links relative to the
    * blog, e.g. "/posts/scala-kotlin/".
    */
  private[scalanews] def absoluteLink(blog: Blog, link: String): String = {
    // java.net.URI drops the "/" between a host with no path and a relative
    // link, so resolve against the site root in that case.
    val base =
      if (blog.url.getPath.isEmpty) blog.url.resolve("/") else blog.url
    scala.util.Try(base.resolve(link.trim).toString).getOrElse(link)
  }

  /** A post in the date range that the keyword filter left out. */
  private[scalanews] final case class SkippedPost(
      title: String,
      link: String,
      blog: String
  )

  /** The entry as an article, or as a skipped post when it doesn't mention
    * Scala. `None` if it has no title, link or publication date in range, or is
    * from a skipped blog.
    */
  private[scalanews] def readEntry(
      blog: Blog,
      entry: SyndEntry,
      range: DateRange
  ): Option[Either[SkippedPost, Article]] =
    for {
      title <- entry.titleOpt
      link <- entry.linkOpt.map(absoluteLink(blog, _))
      published <- entry.publishedOpt
      if range.contains(published) && !blogsToSkipByUrl.exists(link.contains)
    } yield Either.cond(
      mentionsScala(entry),
      Article(
        title,
        entryContent(entry),
        link,
        entry.authorOpt.getOrElse(blog.name),
        published
      ),
      SkippedPost(title, link, blog.name)
    )

  private[scalanews] def toArticle(
      blog: Blog,
      entry: SyndEntry,
      range: DateRange
  ): Option[Article] =
    readEntry(blog, entry, range).flatMap(_.toOption)

  /** Articles fetched from the feeds, the blogs whose feed couldn't be read,
    * and the posts the keyword filter left out.
    */
  private[scalanews] final case class FetchedArticles(
      articles: List[Article],
      failedFeeds: List[String],
      skipped: List[SkippedPost] = Nil
  )

  /** A blog's posts in the date range: the ones the keyword filter left out,
    * and its articles, newest first. Or why its feed couldn't be read (also
    * reported as a warning).
    */
  private[scalanews] def fetchBlog(
      blog: Blog,
      range: DateRange
  ): IO[Either[Throwable, (List[SkippedPost], List[Article])]] =
    Rome.fetchFeed(blog.rss.toURL.toString).flatMap {
      case Left(exception) =>
        Output
          .warn(
            s"Error fetching feed for blog ${blog.name}: ${exception.getMessage}"
          )
          .as(Left(exception))
      case Right(feed) =>
        val (skipped, articles) = feed.getEntries.asScala.toList
          .flatMap(readEntry(blog, _, range))
          .partitionMap(identity)
        IO.pure(
          Right(
            (
              skipped.distinct,
              articles.distinct.sortBy(_.publishedDate.getTime).reverse
            )
          )
        )
    }

  private[scalanews] def fetchArticles(
      range: DateRange,
      configFilePath: Option[String] = None
  ): IO[FetchedArticles] =
    configFilePath.fold(ConfigLoader.load())(ConfigLoader.load).flatMap {
      conf =>
        conf.bloggers
          .traverse(blog => fetchBlog(blog, range).map(blog -> _))
          .map { results =>
            FetchedArticles(
              results.flatMap(_._2.toOption.toList.flatMap(_._2)),
              results.collect { case (blog, Left(_)) => blog.name },
              results.flatMap(_._2.toOption.toList.flatMap(_._1))
            )
          }
    }

  /** A post found by its URL, whether or not the keyword filter passes it. */
  private[scalanews] final case class FoundPost(
      article: Article,
      mentionsScala: Boolean
  )

  /** The post at `url` among a feed's entries. */
  private[scalanews] def findEntry(
      blog: Blog,
      entries: List[SyndEntry],
      url: Uri
  ): Option[FoundPost] =
    entries.collectFirstSome { entry =>
      for {
        title <- entry.titleOpt
        link <- entry.linkOpt.map(absoluteLink(blog, _))
        uri <- Uri.fromString(link).toOption
        if ArticleUrl.same(uri, url)
        published <- entry.publishedOpt
      } yield FoundPost(
        Article(
          title,
          entryContent(entry),
          link,
          entry.authorOpt.getOrElse(blog.name),
          published
        ),
        mentionsScala(entry)
      )
    }

  /** The post at `url`, looked up in the bloggers' feeds: first the ones on the
    * same host, then the rest (e.g. Medium's tag feeds), stopping when it's
    * found. Feeds usually only have a blog's latest posts.
    */
  private[scalanews] def find(
      url: Uri,
      configFilePath: Option[String] = None
  ): IO[Option[FoundPost]] =
    configFilePath.fold(ConfigLoader.load())(ConfigLoader.load).flatMap {
      conf =>
        val host = url.host.map(_.value.toLowerCase)
        val (sameHost, others) = conf.bloggers.partition(blog =>
          List(blog.url, blog.rss)
            .exists(u => Option(u.getHost).map(_.toLowerCase) == host)
        )
        (sameHost ++ others).collectFirstSomeM(blog =>
          Rome.fetchFeed(blog.rss.toString).attempt.map(_.flatten).flatMap {
            case Right(feed) =>
              IO.pure(findEntry(blog, feed.getEntries.asScala.toList, url))
            case Left(error) =>
              Output
                .warn(
                  s"Error fetching feed for blog ${blog.name}: ${error.getMessage}"
                )
                .whenA(sameHost.contains(blog))
                .as(None)
          }
        )
    }
}
