package i2c.agents

import scala.language.implicitConversions

/** ujson turns a Long into a JSON *string* by default (to keep precision past 2^53). Money here is in minor units and
  * far below 2^53, and every MCP tool expects JSON integers, so inside this package a Long becomes a JSON number. */
given longToJson: Conversion[Long, ujson.Value] = l =>
  require(math.abs(l) < (1L << 53), s"$l is too large for a JSON number")
  ujson.Num(l.toDouble)
