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
import cats.effect.syntax.all.*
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

  private[scalanews] def hasScalaWord(text: String): Boolean =
    scalaWord.findFirstIn(text).isDefined

  /** A post with less text than this in its feed is taken to have only a
    * description there, not the post itself.
    */
  private[scalanews] val descriptionMaxChars = 1000

  /** Text that ends where the feed cut the post off, e.g. "and then [...]". */
  private val cutOff = """(?s).*(?:\.\.\.|…)[\])]?""".r

  // A blog's pages read at once.
  private val pageConcurrency = 4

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
      .exists(hasScalaWord)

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

  /** A post from a feed, whether or not the keyword filter passes it. `link` is
    * as the feed gives it, for when it isn't a valid URL.
    */
  private[scalanews] final case class FoundPost(
      article: Article,
      link: String,
      mentionsScala: Boolean
  )

  /** The entry as a post, if its link and publication date are `wanted`. `None`
    * if they aren't, or it has no title, link or date. Checked first, as
    * converting the text of every post in a feed is slow.
    */
  private def readPost(
      blog: Blog,
      entry: SyndEntry,
      wanted: (String, Date) => Boolean
  ): Option[FoundPost] =
    for {
      title <- entry.titleOpt
      link <- entry.linkOpt.map(absoluteLink(blog, _))
      published <- entry.publishedOpt
      if wanted(link, published)
    } yield FoundPost(
      Article(
        title,
        entryContent(entry),
        link,
        entry.authorOpt.getOrElse(blog.name),
        published
      ),
      link,
      mentionsScala(entry)
    )

  /** The entry as a post. `None` if it has no title, link or publication date
    * in range, or is from a skipped blog.
    */
  private[scalanews] def readEntry(
      blog: Blog,
      entry: SyndEntry,
      range: DateRange
  ): Option[FoundPost] =
    readPost(
      blog,
      entry,
      (link, published) =>
        range.contains(published) && !blogsToSkipByUrl.exists(link.contains)
    )

  /** The post's article, or a skipped post when it doesn't mention Scala. */
  private[scalanews] def filterPost(
      blog: Blog,
      post: FoundPost
  ): Either[SkippedPost, Article] =
    Either.cond(
      post.mentionsScala,
      post.article,
      SkippedPost(post.article.title, post.link, blog.name)
    )

  /** Gives a post that the keyword filter would leave out a second chance when
    * its feed only has a short description or the start of the post: its own
    * page is read, and replaces that as the article's text. A page that can't
    * be read leaves the post as it was.
    */
  private[scalanews] def checkPage(
      post: FoundPost,
      readPage: Uri => IO[PostPage]
  ): IO[FoundPost] =
    // Not the Markdown, which has the addresses of links and images.
    val text = Summaries.plainText(post.article.content).trim
    val isDescription = text.length < descriptionMaxChars
    post.article.url match {
      case Some(url)
          if !post.mentionsScala && (isDescription || cutOff.matches(text)) =>
        readPage(url).attempt.flatMap {
          case Right(page) =>
            // The start of the post needn't be stored twice.
            val description = if (isDescription) post.article.content else ""
            IO.pure(
              post.copy(
                article =
                  post.article.copy(content = page.contentWith(description)),
                mentionsScala = page.mentionsScala
              )
            )
          case Left(error) =>
            Output
              .warn(
                s"Couldn't read the page of '${post.article.title}' to check it for Scala: ${error.getMessage} (${url.renderString})"
              )
              .as(post)
        }
      case _ => IO.pure(post)
    }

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
    * reported as a warning). Posts already `stored` pass without reading their
    * pages.
    */
  private[scalanews] def fetchBlog(
      blog: Blog,
      range: DateRange,
      stored: Set[String],
      readPage: Uri => IO[PostPage]
  ): IO[Either[Throwable, (List[SkippedPost], List[Article])]] =
    Rome.fetchFeed(blog.rss.toURL.toString).flatMap {
      case Left(exception) =>
        Output
          .warn(
            s"Error fetching feed for blog ${blog.name}: ${exception.getMessage}"
          )
          .as(Left(exception))
      case Right(feed) =>
        readEntries(blog, feed.getEntries.asScala.toList, range)
          .flatMap(filterPosts(blog, _, stored, readPage))
          .map(Right(_))
    }

  /** The entries' posts. An entry that can't be read is reported as a warning,
    * so it doesn't stop the run.
    */
  private[scalanews] def readEntries(
      blog: Blog,
      entries: List[SyndEntry],
      range: DateRange
  ): IO[List[FoundPost]] =
    entries.traverseFilter(entry =>
      IO(readEntry(blog, entry, range)).handleErrorWith(error =>
        Output
          .warn(
            s"Couldn't read '${entry.titleOpt.getOrElse("")}' in the feed of ${blog.name}: $error"
          )
          .as(None)
      )
    )

  /** The posts the keyword filter leaves out, and the articles, newest first.
    */
  private[scalanews] def filterPosts(
      blog: Blog,
      posts: List[FoundPost],
      stored: Set[String],
      readPage: Uri => IO[PostPage]
  ): IO[(List[SkippedPost], List[Article])] =
    posts.distinct
      .parTraverseN(pageConcurrency)(post =>
        if (post.article.url.exists(url => stored(url.renderString)))
          IO.pure(Right(post.article))
        else checkPage(post, readPage).map(filterPost(blog, _))
      )
      .map(_.partitionMap(identity))
      .map((skipped, articles) =>
        (skipped, articles.sortBy(_.publishedDate.getTime).reverse)
      )

  private[scalanews] def fetchArticles(
      range: DateRange,
      stored: Set[String] = Set.empty,
      configFilePath: Option[String] = None
  ): IO[FetchedArticles] =
    (
      configFilePath.fold(ConfigLoader.load())(ConfigLoader.load).toResource,
      PostPage.reader
    ).tupled.use { (conf, readPage) =>
      conf.bloggers
        .traverse(blog =>
          fetchBlog(blog, range, stored, readPage).map(blog -> _)
        )
        .map { results =>
          FetchedArticles(
            results.flatMap(_._2.toOption.toList.flatMap(_._2)),
            results.collect { case (blog, Left(_)) => blog.name },
            results.flatMap(_._2.toOption.toList.flatMap(_._1))
          )
        }
    }

  /** The post at `url` among a feed's entries. */
  private[scalanews] def findEntry(
      blog: Blog,
      entries: List[SyndEntry],
      url: Uri
  ): Option[FoundPost] =
    entries.collectFirstSome(
      readPost(
        blog,
        _,
        (link, _) => Uri.fromString(link).exists(ArticleUrl.same(_, url))
      )
    )

  /** The post at `url`, looked up in the bloggers' feeds: first the ones on the
    * same host, then the rest (e.g. Medium's tag feeds), stopping when it's
    * found. Feeds usually only have a blog's latest posts. Its page is read if
    * the feed says too little.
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
              findEntry(blog, feed.getEntries.asScala.toList, url)
                .traverse(post => PostPage.reader.use(checkPage(post, _)))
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
