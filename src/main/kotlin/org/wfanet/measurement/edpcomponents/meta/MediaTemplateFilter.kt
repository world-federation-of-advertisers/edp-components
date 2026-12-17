/*
 * Copyright 2026 The Cross-Media Measurement Authors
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

package org.wfanet.measurement.edpcomponents.meta

/**
 * Recognizes a CEL filter that admits every media type.
 *
 * cross-media-measurement turns an impression qualification filter into a condition that one of the
 * event templates of its media types is set. A filter that admits every media type with no further
 * terms, such as the AMI filter, becomes a disjunction of presence checks over every media event
 * template, e.g. `(display != null) || (other != null) || (video != null)`. When every impression
 * sets one of those templates, that filter selects every impression, so it can be answered as an
 * unfiltered count.
 *
 * Matching is deliberately strict: only a disjunction of `<template> != null` terms, optionally
 * parenthesized, whose templates are exactly the configured ones. Anything else, including a
 * conjunction with demographic or engagement terms, does not match.
 */
internal object MediaTemplateFilter {
  private val PRESENCE_TERM = Regex("""([A-Za-z_][A-Za-z0-9_]*)\s*!=\s*null""")

  /**
   * Returns whether [expression] admits every template in [mediaTemplates] and nothing else.
   *
   * @param expression the request's CEL filter expression
   * @param mediaTemplates names of every media event template of the deployment's event message;
   *   empty disables matching
   */
  fun admitsEveryMediaTemplate(expression: String, mediaTemplates: Set<String>): Boolean {
    if (mediaTemplates.isEmpty()) {
      return false
    }
    val body = stripEnclosingParentheses(expression.trim()) ?: return false
    val disjuncts = splitTopLevel(body, "||") ?: return false
    val templates = mutableSetOf<String>()
    for (disjunct in disjuncts) {
      val term = stripEnclosingParentheses(disjunct.trim()) ?: return false
      val match = PRESENCE_TERM.matchEntire(term) ?: return false
      templates += match.groupValues[1]
    }
    return templates == mediaTemplates
  }

  /**
   * Removes parentheses that enclose all of [expression], repeatedly, or returns null if its
   * parentheses are unbalanced.
   */
  private fun stripEnclosingParentheses(expression: String): String? {
    var current = expression
    while (current.startsWith("(")) {
      val close = matchingParenthesis(current) ?: return null
      if (close != current.lastIndex) {
        break
      }
      current = current.substring(1, close).trim()
    }
    return current
  }

  /** Returns the index of the parenthesis closing the one at index 0, or null if there is none. */
  private fun matchingParenthesis(expression: String): Int? {
    var depth = 0
    for ((index, char) in expression.withIndex()) {
      when (char) {
        '(' -> depth++
        ')' -> {
          depth--
          if (depth == 0) {
            return index
          }
        }
      }
    }
    return null
  }

  /**
   * Splits [expression] on [operator] where it is outside parentheses, or returns null if its
   * parentheses are unbalanced.
   */
  private fun splitTopLevel(expression: String, operator: String): List<String>? {
    val parts = mutableListOf<String>()
    var depth = 0
    var start = 0
    var index = 0
    while (index < expression.length) {
      when {
        expression[index] == '(' -> depth++
        expression[index] == ')' -> {
          depth--
          if (depth < 0) {
            return null
          }
        }
        depth == 0 && expression.startsWith(operator, index) -> {
          parts += expression.substring(start, index)
          index += operator.length
          start = index
          continue
        }
      }
      index++
    }
    if (depth != 0) {
      return null
    }
    parts += expression.substring(start)
    return parts
  }
}
