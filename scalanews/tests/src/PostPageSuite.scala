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

import cats.effect.IO
import munit.CatsEffectSuite
import org.http4s.{Charset, HttpApp, MediaType, Response, Status, Uri}
import org.http4s.client.Client
import org.http4s.client.middleware.FollowRedirect
import org.http4s.headers.{Location, `Content-Type`}

class PostPageSuite extends CatsEffectSuite {

  private def page(article: String, head: String = "", around: String = "") =
    s"<html><head>$head</head><body>$around<article>$article</article></body></html>"

  private def parsed(html: String): PostPage =
    PostPage.parse(html).getOrElse(fail("no article found"))

  test("parse - a Scala tag is enough, in the page's head or its article") {
    val inHead = parsed(
      page(
        "<p>Monads.</p>",
        head = """<meta property="article:tag" content="Scala">
                 |<meta property="article:tag" content="Monad">""".stripMargin
      )
    )
    assertEquals(inHead.tags, List("Scala", "Monad"))
    assert(inHead.mentionsScala)

    val inFooter = parsed(
      page("""<p>Monads.</p><footer><a href="/tags/scala/">#Scala</a></footer>""")
    )
    assertEquals(inFooter.tags, List("Scala"))
    assert(inFooter.mentionsScala)
    assert(!inFooter.mentionsInText)
  }

  test("parse - without tags, a code block marked as Scala is enough") {
    List(
      """<pre><code class="language-scala" data-lang="scala">val x = 1</code></pre>""",
      """<div class="highlight-source-scala"><pre>val x = 1</pre></div>""",
      """<figure class="highlight scala"><pre>val x = 1</pre></figure>""",
      """<pre class="brush: scala; gutter: false">val x = 1</pre>""",
      """<pre data-language="Scala"><code>val x = 1</code></pre>""",
      """<pre><code class="language-scala3">val x = 1</code></pre>""",
      """<pre class="src src-scala">val x = 1</pre>""",
      """<div class="highlight-scala"><pre>val x = 1</pre></div>"""
    ).foreach { code =>
      val result = parsed(page(s"<p>The Reader monad.</p>$code"))
      assert(result.hasScalaCode, code)
      assert(result.mentionsScala, code)
      assert(!result.mentionsInText, code)
    }
  }

  test("parse - without tags or marked code, a mention in the text is enough") {
    assert(parsed(page("<p>Monads in Scala.</p>")).mentionsScala)
    assert(parsed(page("<p>Built with sbt.</p>")).mentionsScala)
  }

  test("parse - a post about something else doesn't pass") {
    val result = parsed(
      page(
        """<p>A scalable service.</p>
          |<pre><code class="language-rust">let x = 1;</code></pre>
          |<a href="/tags/scalability/">Scalability</a>""".stripMargin
      )
    )
    assertEquals(result.tags, List("Scalability"))
    assert(!result.mentionsScala)
  }

  test("parse - Scala outside the article's own text doesn't count") {
    val menu = """<nav><a href="/tags/scala/">Scala</a></nav>"""
    assert(!parsed(page("<p>Vim setup.</p>", around = menu)).mentionsScala)
    assert(
      !parsed(
        page("<p>Vim setup.</p><aside>More posts: Scala tips</aside>")
      ).mentionsScala
    )
  }

  test("parse - tags in a menu or sidebar inside the article don't count") {
    List("nav", "aside").foreach { element =>
      val result = parsed(
        s"""<main><p>Vim setup.</p>
           |<$element><a href="/tags/scala/">Scala</a></$element></main>""".stripMargin
      )
      assertEquals(result.tags, Nil)
      assert(!result.mentionsScala)
    }
  }

  test("parse - related posts inside the article don't count") {
    val card = """<h3>Scala tips</h3><a href="/tags/scala/">Scala</a>"""
    List(
      s"""<div class="related">$card</div>""",
      s"""<section id="related-posts">$card</section>""",
      s"""<footer><article>$card</article></footer>""",
      s"""<div class="cards"><article>$card</article></div>"""
    ).foreach { related =>
      val result = parsed(
        page(s"""<p>Vim setup.</p><a href="/tags/vim/">Vim</a>$related""")
      )
      assertEquals(result.tags, List("Vim"), related)
      assert(!result.mentionsScala, related)
    }
  }

  test("parse - an element around the post isn't taken for related posts") {
    List(
      """<div class="has-related"><article><h1>Tips</h1><p>Scala tips.</p></article></div>""",
      """<h1>Tips</h1><div class="has-related"><article><p>Scala tips.</p></article></div>""",
      """<article><p>Tips.</p><div id="related-work">Scala tips.</div></article>"""
    ).foreach(html => assert(parsed(html).mentionsScala, html))
  }

  test("parse - the page's own tag metadata is used over tag links") {
    val result = parsed(
      page(
        """<p>A look back.</p><a href="/tags/scala/">Scala</a>""",
        head = """<meta property="article:tag" content="meta">"""
      )
    )
    assertEquals(result.tags, List("meta"))
  }

  test("isScalaTag - accepts names run together, but not scalability") {
    List("Scala", "scala3", "Scala 3", "ScalaJS", "scala-native", "scalatest", "sbt")
      .foreach(tag => assert(PostPage.isScalaTag(tag), tag))
    List("scalability", "Scalable", "scalar", "scalars", "escalation", "Rust")
      .foreach(tag => assert(!PostPage.isScalaTag(tag), tag))
  }

  test("parse - main is used when the post is next to cards for others") {
    val cards = "<article>Scala tips</article><article>Mill tips</article>"
    val vim = parsed(
      s"<main><div><p>A long post about Vim and its plugins.</p></div>$cards</main>"
    )
    assert(!vim.mentionsScala)
    assert(vim.markdown.contains("A long post about Vim"))
    // A little text around the articles doesn't make the whole page the post.
    assertEquals(
      parsed(
        s"<main><p>By Jane</p><article>A post about Vim.</article>$cards</main>"
      ).markdown.trim,
      "A post about Vim."
    )
  }

  test("parse - a small article and the text around it are both kept") {
    val author = "<article>Jane, an engineer</article>"
    val besideAuthor = parsed(
      s"<main><div>${"A post about Scala. " * 10}</div>$author</main>"
    )
    assert(besideAuthor.mentionsScala)
    val short = parsed(
      s"<main><article>Scala monads.</article><div>${"Nice post! " * 50}</div></main>"
    )
    assert(short.mentionsScala)
  }

  test("parse - a post found by its class has its tags") {
    val result = parsed(
      """<body><div class="post"><div class="post-content"><p>Streams.</p></div>
        |<div class="post-footer"><a href="/search/label/scala">scala</a></div>
        |</div></body>""".stripMargin
    )
    assertEquals(result.tags, List("scala"))
  }

  test("parse - an article that only wraps the post's own is seen through") {
    val body = "Monads in Scala are fun. " * 10
    val result = parsed(
      s"<article><h1>The Writer Monad</h1><article>$body</article></article>"
    )
    assertEquals(result.markdown.trim, body.trim)
  }

  test("parse - comments don't count") {
    assert(
      !parsed(
        page(
          s"""<p>Vim setup.</p><div id="comments"><article>${"In Scala... " * 50}</article></div>"""
        )
      ).mentionsScala
    )
  }

  test("parse - without an article or main, the post is found by its class") {
    val result = parsed(
      """<body><div class="sidebar">Scala tips</div>
        |<div class="post-content"><p>Vim setup.</p></div></body>""".stripMargin
    )
    assertEquals(result.markdown.trim, "Vim setup.")
  }

  test("parse - otherwise the body is used, without its header and tag links") {
    val result = parsed(
      """<body><header>My Scala blog</header><div><p>Vim setup.</p>
        |<a href="/tags/scala/">S</a></div><footer>Made with sbt</footer></body>""".stripMargin
    )
    assertEquals(result.tags, Nil)
    assert(!result.mentionsScala)
    assert(
      parsed(
        """<body><pre><code class="language-scala">x</code></pre></body>"""
      ).mentionsScala
    )
  }

  test("parse - the longest article is used, or else the main element") {
    val related = "<article>Scala tips</article>"
    assert(
      !parsed(page("<p>A long post about Vim.</p>", around = related)).mentionsScala
    )
    assert(
      parsed("<body><main><p>Scala tips</p></main></body>").mentionsScala
    )
    assertEquals(PostPage.parse("<body><nav>Scala tips</nav></body>"), None)
    assertEquals(PostPage.parse(""), None)
  }

  test("contentWith - has the tags, the description and the article") {
    val content = parsed(
      page("""<h2>Definition</h2><p>It is a <b>monad</b>.</p>
             |<a rel="tag" href="/t/scala">Scala</a>""".stripMargin)
    ).contentWith("About the Writer monad.\n")
    assert(
      content.startsWith("#### Tags: Scala\n\nAbout the Writer monad.\n\n"),
      content
    )
    assert(content.contains("It is a **monad**."), content)
    // The tags don't end up in plain summaries.
    assert(
      Summaries
        .simpleSummary(content)
        .exists(_.value.startsWith("About the Writer monad."))
    )
  }

  test("contentWith - leaves embedded images out") {
    val image = s"data:image/png;base64,${"A" * 3000}"
    val content = parsed(page(s"""<p>Scala.</p><img src="$image">"""))
      .contentWith(s"A post. ![]($image)")
    assertEquals(content, "A post.\n\nScala.")
  }

  // -- Reading pages, from an app instead of the network ---------------------

  private val html = page("<p>Café: Scala tips</p>")

  private val client = FollowRedirect(5)(
    Client.fromHttpApp(HttpApp[IO] { request =>
      IO.pure(request.uri.path.renderString match {
        case "/post" => Response[IO]().withEntity(html)
        case "/latin1" =>
          Response[IO]()
            .withBodyStream(fs2.Stream.emits(html.getBytes("ISO-8859-1")))
            .withContentType(
              `Content-Type`(MediaType.text.html, Charset.`ISO-8859-1`)
            )
        case "/moved" =>
          Response[IO](Status.MovedPermanently)
            .putHeaders(Location(Uri.unsafeFromString("/post")))
        case "/nested" =>
          Response[IO]().withEntity(s"<article>${"<span>x" * 20000}</article>")
        case "/empty" => Response[IO]().withEntity("<html></html>")
        case _        => Response[IO](Status.Forbidden)
      })
    })
  )

  private def read(path: String) =
    PostPage.read(client, Uri.unsafeFromString(s"https://example.com$path"))

  test("read - reads the page, following redirects and using its charset") {
    for {
      post <- read("/post")
      moved <- read("/moved")
      latin1 <- read("/latin1")
    } yield {
      assertEquals(post.markdown.trim, "Café: Scala tips")
      assertEquals(moved, post)
      assertEquals(latin1, post)
    }
  }

  test("read - fails for an error response or a page without an article") {
    for {
      refused <- read("/refused").attempt
      empty <- read("/empty").attempt
      nested <- read("/nested").attempt
    } yield {
      assertEquals(refused.left.map(_.getMessage), Left("HTTP 403"))
      assertEquals(
        empty.left.map(_.getMessage),
        Left("no article found on the page")
      )
      assertEquals(
        nested.left.map(_.getMessage),
        Left("its HTML is nested too deeply")
      )
    }
  }
}
