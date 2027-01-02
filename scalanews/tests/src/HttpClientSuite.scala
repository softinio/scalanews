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

import scala.io.Source.fromInputStream
import cats.effect.*
import cats.syntax.all.*
import munit.CatsEffectSuite

import cats.effect.unsafe.IORuntime

import com.softinio.scalanews.TestTags.*

class HttpClientSuite extends CatsEffectSuite {

  implicit val runtime: IORuntime = cats.effect.unsafe.IORuntime.global
  test("pages - reads pages with large headers, following redirects") {
    import com.sun.net.httpserver.HttpServer
    import java.net.{InetAddress, InetSocketAddress}

    val server = Resource.make(IO.blocking {
      val s = HttpServer.create(
        new InetSocketAddress(InetAddress.getLoopbackAddress, 0),
        0
      )
      s.createContext(
        "/",
        exchange => {
          val headers = exchange.getResponseHeaders
          if (exchange.getRequestURI.getPath == "/moved") {
            headers.add("Location", "/post")
            exchange.sendResponseHeaders(301, -1)
          } else {
            headers.add("Content-Security-Policy", "x" * 10000)
            val body = "<article>Scala tips</article>".getBytes("UTF-8")
            exchange.sendResponseHeaders(200, body.length)
            exchange.getResponseBody.write(body)
          }
          exchange.close()
        }
      )
      s.start()
      s
    })(s => IO.blocking(s.stop(0)))

    (server, PostPage.reader).tupled.use { (s, read) =>
      read(
        org.http4s.Uri.unsafeFromString(
          s"http://127.0.0.1:${s.getAddress.getPort}/moved"
        )
      ).map(page => assert(page.mentionsScala))
    }
  }

  test("Fetch Rss".tag(IntegrationTest)) {
    val result = HttpClient.fetchRss("https://www.softinio.com/index.xml")
    val obtained = result.use { res =>
      val resultStr = fromInputStream(res).mkString
      IO(resultStr.contains("<rss") && resultStr.contains("<item>"))
    }
    assertIO(obtained, true)
  }
}
