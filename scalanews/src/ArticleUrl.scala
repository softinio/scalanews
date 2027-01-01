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

import org.http4s.Uri

/** Matching article URLs given by hand with the ones in the feeds. */
private[scalanews] object ArticleUrl {

  def parse(text: String): Either[String, Uri] =
    Uri
      .fromString(text.trim)
      .toOption
      .filter(uri =>
        uri.host.isDefined && uri.scheme
          .exists(s => s == Uri.Scheme.http || s == Uri.Scheme.https)
      )
      .toRight(s"'$text' isn't an http(s) URL")

  /** Whether two URLs are for the same page, ignoring what often differs
    * between a feed's link and the one in the browser: the scheme, "www.", a
    * trailing slash, the fragment and tracking parameters.
    */
  def same(a: Uri, b: Uri): Boolean = key(a) == key(b)

  private def key(uri: Uri) = (
    uri.host.map(_.value.toLowerCase.stripPrefix("www.")),
    uri.path.renderString.stripSuffix("/"),
    uri.query.pairs.filterNot((name, _) =>
      name == "source" || name.startsWith("utm_") || name.startsWith("pk_")
    )
  )
}
