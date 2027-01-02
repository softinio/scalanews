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

import java.io.ByteArrayInputStream

import cats.effect.*
import org.http4s.{Method, Request, Uri}
import org.http4s.client.Client
import org.jsoup.Jsoup
import org.jsoup.nodes.{Document, Element}

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import com.softinio.scalanews.algebra.Article

/** The article on a post's own web page, for posts whose feed entry says too
  * little about them.
  *
  * @param markdown
  *   the article's text, without menus, sidebars and the like
  * @param tags
  *   the tags the page gives the post
  * @param hasScalaCode
  *   whether a code block is marked as Scala or sbt
  * @param mentionsInText
  *   whether the article's text mentions Scala or sbt
  */
private[scalanews] final case class PostPage(
    markdown: String,
    tags: List[String],
    hasScalaCode: Boolean,
    mentionsInText: Boolean
) {

  /** Any one of these is enough: not every blogger tags their posts, or names
    * the language in the text.
    */
  def mentionsScala: Boolean =
    tags.exists(PostPage.isScalaTag) || hasScalaCode || mentionsInText

  /** The text to store for the post: its tags, what the feed said, and the
    * article. The tags are a heading, which plain summaries leave out, so those
    * still start with the blogger's own description. The description is added
    * as plain text: images embedded in it can be longer than any article.
    */
  def contentWith(feedText: String): String =
    (Option.when(tags.nonEmpty)(s"#### Tags: ${tags.mkString(", ")}").toList ++
      List(Summaries.plainText(feedText).trim, markdown.trim)
        .filter(_.nonEmpty)).mkString("\n\n")
}

private[scalanews] object PostPage {
  private val timeout = 20.seconds
  private val maxBytes = 5L * 1024 * 1024

  private val scalaNames = Set("scala", "scala2", "scala3", "sbt")

  // Tags are often run together, as in "scala3" or "scalajs", but "scalable",
  // "scalability" and "scalar" are about something else.
  private val scalaTag = """(?i)\b(?:sbt|scala(?!ble|bly|bility|rs?\b))""".r

  private[scalanews] def isScalaTag(tag: String): Boolean =
    scalaTag.findFirstIn(tag).isDefined

  // How highlighters mark a block's language, e.g. class="language-scala",
  // class="highlight-source-scala" or class="highlight scala".
  private val languagePrefixes =
    List(
      "language-",
      "lang-",
      "highlight-source-",
      "highlight-", // Sphinx
      "src-", // Org mode
      "brush:"
    )

  private val languageAttributes = List("data-lang", "data-language", "lang")

  // Parts of a page with other posts' tags and titles, or other people's text.
  private val menus = "nav, aside"
  private val comments = "#comments, #disqus_thread, .comments, .comment-list"
  private val relatedPosts =
    "[class~=(?i)\\brelated\\b(?!-work)], [id~=(?i)\\brelated\\b(?!-work)]"

  private val notArticleText =
    "script, style, noscript, template, svg, form, footer, img[src^=data:]"

  // Where blogs without an article or main element often have the post.
  // The whole post is better than its body, as it has the tags too.
  private val postClasses =
    List(
      ".post, .hentry, .blog-post",
      "[itemprop=articleBody], .post-body, .entry-content, .post-content"
    )

  // How many times more text one element needs to be chosen over another that
  // would otherwise be taken for the post.
  private val muchMoreText = 2

  private val tagLinks =
    "a[rel~=(?i)\\btag\\b], a[href*=/tag/], a[href*=/tags/], " +
      "a[href*=/category/], a[href*=/categories/], a[href*=/label/]"

  /** Reads pages with one client. */
  def reader: Resource[IO, Uri => IO[PostPage]] =
    HttpClient.pages.map(client => read(client, _))

  /** Fetches a post's page and finds the article on it. Fails when the page
    * can't be fetched or has no recognisable article.
    */
  def read(client: Client[IO], url: Uri): IO[PostPage] =
    client
      .run(Request[IO](Method.GET, url))
      .use { response =>
        if (response.status.isSuccess)
          response.body.take(maxBytes).compile.to(Array).flatMap { bytes =>
            IO.blocking(
              Jsoup.parse(
                new ByteArrayInputStream(bytes),
                // jsoup looks for the charset in the page if it's null.
                response.charset.map(_.nioCharset.name).orNull,
                url.renderString
              )
            )
          }
        else
          IO.raiseError(new RuntimeException(s"HTTP ${response.status.code}"))
      }
      .timeout(timeout)
      .flatMap(document =>
        IO.fromOption(fromDocument(document))(
          new RuntimeException("no article found on the page")
        )
      )

  def parse(html: String): Option[PostPage] = fromDocument(Jsoup.parse(html))

  private def fromDocument(document: Document): Option[PostPage] = {
    removeOtherPosts(document)
    postElement(document).map { post =>
      // Tags are often in the post's footer, so they're read first.
      val tags = pageTags(document, post)
      post.select(notArticleText).remove()
      PostPage(
        Article.toMarkdown(post.html),
        tags,
        hasScalaCode(post),
        Feeds.hasScalaWord(post.text)
      )
    }
  }

  private def elements(parent: Element, selector: String): List[Element] =
    parent.select(selector).asScala.toList

  private def removeOtherPosts(document: Document): Unit = {
    document.select(s"$menus, $comments").remove()
    // A class such as "has-related" can be on an element around the post.
    val post = elements(document, "article").maxByOption(_.text.length)
    elements(document, relatedPosts)
      .filter(related =>
        related.select("h1, main").isEmpty &&
          !post.exists(p => (p eq related) || p.parents.contains(related))
      )
      .foreach(_.remove())
  }

  /** The element with the post: the page's `<article>` or `<main>`, or else the
    * first thing that looks like a post, or the page without its header. The
    * less is known about it, the more of the page may not be the post, which
    * can mention Scala whatever the post is about.
    */
  private def postElement(document: Document): Option[Element] = {
    val articles = elements(document, "article")
      .filterNot(_.parents.asScala.exists(_.normalName == "article"))
      .filter(_.hasText)
    val main = elements(document, "main, [role=main]").filter(_.hasText)

    articles match {
      case Nil =>
        (main :: postClasses.map(elements(document, _)))
          .flatMap(_.filter(_.hasText).maxByOption(_.text.length))
          .headOption
          .orElse(pageBody(document))
      case only :: Nil =>
        // Either the post, or something small next to it such as a card about
        // its author. That can't be told from a short post with a lot around
        // it, so all of it is kept.
        val post = withoutCards(only)
        Some(main.find(hasMuchMoreText(_, post)).getOrElse(post))
      case several =>
        // One of them is the post, or they are all cards for other posts and
        // the post is next to them.
        val longest = several.map(withoutCards).maxBy(_.text.length)
        Some(
          main
            .map(withoutNested)
            .find(hasMuchMoreText(_, longest))
            .getOrElse(longest)
        )
    }
  }

  private def hasMuchMoreText(a: Element, b: Element): Boolean =
    a.text.length > b.text.length * muchMoreText

  private def withoutNested(element: Element): Element = {
    val own = element.clone()
    elements(own, "article").filter(_ ne own).foreach(_.remove())
    own
  }

  /** An article without the ones inside it, which are cards for other posts,
    * unless it's just a wrapper around the post's own.
    */
  private def withoutCards(article: Element): Element = {
    val own = withoutNested(article)
    elements(article, "article")
      .filter(_ ne article)
      .maxByOption(_.text.length)
      .filter(hasMuchMoreText(_, own))
      .getOrElse(own)
  }

  private def pageBody(document: Document): Option[Element] = {
    document.select("header").remove()
    Option(document.body).filter(_.hasText)
  }

  /** The tags in the page's metadata, which are only the post's own, or else
    * the tags the post links to.
    */
  private def pageTags(document: Document, post: Element): List[String] = {
    def clean(tags: Iterable[String]): List[String] =
      tags
        .map(_.trim.stripPrefix("#").trim)
        .filter(_.nonEmpty)
        .toList
        .distinctBy(_.toLowerCase)

    clean(
      document
        .select("meta[property=article:tag]")
        .asScala
        .map(_.attr("content"))
    ) match {
      // The body can have a list of all the blog's tags.
      case Nil if post.normalName == "body" => Nil
      case Nil  => clean(post.select(tagLinks).asScala.map(_.text))
      case tags => tags
    }
  }

  /** The language can be on the code element or on one around it. */
  private def hasScalaCode(article: Element): Boolean = {
    def marked(element: Element): Boolean =
      languageAttributes
        .map(element.attr(_).trim.toLowerCase)
        .exists(scalaNames) ||
        element.classNames.asScala.exists { name =>
          val lower = name.toLowerCase.stripSuffix(";")
          scalaNames(
            languagePrefixes.foldLeft(lower)((n, prefix) =>
              n.stripPrefix(prefix)
            )
          )
        }

    article
      .select("pre, code")
      .asScala
      .exists(code =>
        (code :: code.parents.asScala.toList.takeWhile(_ ne article))
          .exists(marked)
      )
  }
}
