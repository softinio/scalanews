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

import munit.FunSuite
import org.http4s.Uri

class ArticleUrlSuite extends FunSuite {
  private def same(a: String, b: String) =
    ArticleUrl.same(Uri.unsafeFromString(a), Uri.unsafeFromString(b))

  test("parse - only http(s) URLs with a host") {
    assert(ArticleUrl.parse(" https://example.com/post ").isRight)
    assert(ArticleUrl.parse("example.com/post").isLeft)
    assert(ArticleUrl.parse("ftp://example.com/post").isLeft)
    assert(ArticleUrl.parse("not a url").isLeft)
  }

  test("same - ignores what differs between a feed's link and a browser's") {
    val url = "https://example.com/post"
    assert(same(url, "http://www.Example.com/post/#intro"))
    assert(same(url, "https://example.com/post?source=rss------scala-5"))
    assert(same(url, "https://example.com/post?utm_source=x&utm_medium=y"))
    assert(same(url, "https://example.com/post?pk_campaign=rss"))
  }

  test("same - different pages are different") {
    assert(!same("https://example.com/post", "https://example.com/other"))
    assert(!same("https://example.com/post", "https://example.org/post"))
    assert(!same("https://example.com/?p=1", "https://example.com/?p=2"))
  }
}
