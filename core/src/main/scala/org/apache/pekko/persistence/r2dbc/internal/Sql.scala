/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2021 - 2023 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.r2dbc.internal

import scala.annotation.varargs

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.annotation.InternalStableApi
import pekko.persistence.r2dbc.Dialect

/**
 * INTERNAL API: Utility to format SQL strings. Replaces `?` with numbered `\$1`, `\$2` for bind parameters. Trims
 * whitespace, including line breaks.
 */
@InternalStableApi
object Sql {

  private val LikeEscapeCharacter = '!'
  private[r2dbc] val LikeEscapeClause = s"ESCAPE '$LikeEscapeCharacter'"

  /** A LIKE pattern for a literal prefix, using [[LikeEscapeClause]]. */
  private[r2dbc] def literalLikePrefix(prefix: String): String = {
    def reserved(c: Char): Boolean = c == LikeEscapeCharacter || c == '%' || c == '_'

    var i = 0
    while (i < prefix.length && !reserved(prefix.charAt(i))) i += 1
    if (i == prefix.length) prefix + "%"
    else {
      val pattern = new java.lang.StringBuilder(prefix.length + 2)
      pattern.append(prefix, 0, i)
      while (i < prefix.length) {
        val c = prefix.charAt(i)
        if (reserved(c)) pattern.append(LikeEscapeCharacter)
        pattern.append(c)
        i += 1
      }
      pattern.append('%').toString
    }
  }

  /**
   * INTERNAL API
   */
  @InternalApi
  private[r2dbc] implicit class DialectOps(dialect: Dialect) {
    def replaceParameters(sql: String): String = {
      dialect match {
        case Dialect.Postgres | Dialect.Yugabyte | Dialect.H2 =>
          fillInParameterNumbers(sql)
        case Dialect.MySQL | Dialect.MariaDB =>
          sql
        case Dialect.Oracle =>
          replaceLimit(sql)
      }
    }
  }

  /**
   * Scala string interpolation with `sql` prefix. Replaces `?` with numbered `\$1`, `\$2` for bind parameters. Use `??`
   * to include a literal `?`. Trims whitespace, including line breaks. Standard string interpolation arguments `$` can
   * be used.
   */
  implicit class Interpolation(val sc: StringContext) extends AnyVal {
    def sql(args: Any*): String =
      fillInParameterNumbers(trimLineBreaks(sc.s(args: _*)))
  }

  /**
   * INTERNAL API
   */
  @InternalApi
  private[pekko] implicit class DialectInterpolation(val sc: StringContext) extends AnyVal {
    def sql(args: Any*)(implicit dialect: Dialect): String =
      dialect.replaceParameters(trimLineBreaks(sc.s(args: _*)))
  }

  /**
   * Java API: Replaces `?` with numbered `\$1`, `\$2` for bind parameters. Use `??` to include a literal `?`. Trims
   * whitespace, including line breaks. The arguments are used like in `java.lang.String.format`.
   */
  @varargs
  def format(sql: String, args: AnyRef*): String =
    fillInParameterNumbers(trimLineBreaks(sql.format(args)))

  private def fillInParameterNumbers(sql: String): String = {
    if (sql.indexOf('?') == -1) {
      sql
    } else {
      val sb = new java.lang.StringBuilder(sql.length + 10)
      var n = 0
      var i = 0
      def isNext(d: Char): Boolean = (i < sql.length - 1) && (sql.charAt(i + 1) == d)
      while (i < sql.length) {
        val c = sql.charAt(i)
        if (c == '?' && isNext('?')) {
          sb.append('?')
          i += 1 // advance past extra '?'
        } else if (c == '?') {
          n += 1
          sb.append('$').append(n)
        } else {
          sb.append(c)
        }
        i += 1
      }
      sb.toString
    }
  }

  private val TrailingLimit = """(?i)\bLIMIT\s+(\?|\d+)$""".r

  /**
   * Oracle doesn't support `LIMIT`, so a trailing `LIMIT ?` or `LIMIT n` is replaced with `FETCH FIRST ? ROWS ONLY`.
   */
  private def replaceLimit(sql: String): String =
    TrailingLimit.replaceFirstIn(sql, "FETCH FIRST $1 ROWS ONLY")

  private def trimLineBreaks(sql: String): String = {
    if (sql.indexOf('\n') == -1) {
      sql.trim
    } else {
      sql.trim.split('\n').map(_.trim).mkString(" ")
    }
  }

}
