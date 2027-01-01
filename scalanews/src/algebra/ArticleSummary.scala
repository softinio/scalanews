/*
 * Copyright 2026 Salar Rahmanian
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

package com.softinio.scalanews.algebra

/** A non-empty, single-line article summary of at most
  * [[ArticleSummary.MaxLength]] characters.
  */
opaque type ArticleSummary = String

object ArticleSummary {
  val MaxLength = 200

  // A shorter summary than this isn't worth ending at a full sentence for.
  private val minSentenceLength = 80

  // Followed by a lowercase letter it's more likely an abbreviation ("e.g.").
  private val sentenceEnd = """[.!?](?=\s+[^\s\p{Ll}])""".r

  /** Collapses whitespace and fits the text into [[MaxLength]]: text that's too
    * long ends at its last full sentence that fits, or else after a whole word,
    * with "…". `None` if nothing is left.
    */
  def from(text: String): Option[ArticleSummary] = {
    val flat = text.split("\\s+").filter(_.nonEmpty).mkString(" ")
    val fitted =
      if (flat.length <= MaxLength) flat
      else
        sentenceEnd
          .findAllMatchIn(flat)
          .map(_.end)
          .takeWhile(_ <= MaxLength)
          .filter(_ >= minSentenceLength)
          .toList
          .lastOption
          .fold(cutAtWord(flat))(flat.take)
    Option.when(fitted.nonEmpty)(fitted)
  }

  private def cutAtWord(text: String): String = {
    val cut = text.take(MaxLength)
    val words = cut.lastIndexOf(' ') match {
      case -1 => cut.dropRight(1)
      case i  => cut.take(i)
    }
    words.replaceAll("[\\s,;:–—-]+$", "") + "…"
  }

  extension (summary: ArticleSummary) def value: String = summary
}
