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

package com.softinio.scalanews.db

import cats.effect.*
import cats.syntax.all.*
import com.softinio.duck4s.DuckDBConnection
import fs2.io.file.Files
import munit.CatsEffectSuite

import java.time.LocalDate
import java.util.UUID

import com.softinio.scalanews.db.tables.{
  ArticleSchema,
  CheckResults,
  ManualInclusion,
  ManualInclusionRepository
}

class ManualInclusionRepositorySuite extends CatsEffectSuite {

  private def withDb[A](test: DuckDBConnection => IO[A]): IO[A] =
    Files[IO].tempDirectory.use(dir =>
      Database.connect((dir / "test.db").toString, Database.tables).use(test)
    )

  private val inclusion = ManualInclusion(
    UUID.randomUUID(),
    LocalDate.of(2026, 12, 31),
    CheckResults(
      mentionsScala = false,
      aboutScala = Some(true),
      notAnnouncement = Some(false),
      notPromotional = Some(true)
    ),
    Some("A major release")
  )

  test("save - stores the checks, edition and reason") {
    withDb(conn =>
      ManualInclusionRepository.save(conn, inclusion) >>
        ManualInclusionRepository.findAll(conn)
    ).assertEquals(List(inclusion))
  }

  test("save - checks jev couldn't make and no reason are stored as unknown") {
    val unknown = inclusion.copy(
      checks = CheckResults(true, None, None, None),
      reason = None
    )
    withDb(conn =>
      ManualInclusionRepository.save(conn, unknown) >>
        ManualInclusionRepository.findAll(conn)
    ).assertEquals(List(unknown))
  }

  test("save - replaces an earlier inclusion of the same article") {
    val changed = inclusion.copy(reason = None)
    withDb(conn =>
      ManualInclusionRepository.save(conn, inclusion) >>
        ManualInclusionRepository.save(conn, changed) >>
        ManualInclusionRepository.findAll(conn)
    ).assertEquals(List(changed))
  }

  test("connect - adds the table to a database made before it existed") {
    Files[IO].tempDirectory.use { dir =>
      val path = (dir / "test.db").toString
      Database.connect(path, Seq(ArticleSchema)).use_ >>
        Database
          .connect(path, Database.tables)
          .use(ManualInclusionRepository.findAll)
          .assertEquals(Nil)
    }
  }
}
