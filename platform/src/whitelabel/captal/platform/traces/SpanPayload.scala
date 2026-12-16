package whitelabel.captal.platform.traces

import scala.annotation.tailrec

import io.opentelemetry.api.common.{Attributes, AttributesBuilder}
import whitelabel.captal.core.annotations.{Sensitivity, sensitive}
import zio.Chunk
import zio.schema.Schema

/** A command or an event as attributes, read through its schema: each field under a dotted key —
  * `command.payload.redirect.apMac` — so that a trace can be searched by any of them. An enum's
  * value is its case: the case's name where it has no fields, and under `.type` beside them where
  * it has. What a field marked [[sensitive]] holds, or a value whose type's schema is, shows as
  * pseudonyms instead ([[Pseudonyms]]).
  */
object SpanPayload:

  /** The most items of one collection a span lists. */
  private val MaxItems = 20

  /** The most characters of one value a span shows: a stylesheet or an icon is a field too. */
  private val MaxText = 1000

  /** `value`'s fields, each under `prefix`. */
  def attributes[A](
      prefix: String,
      schema: Schema[A],
      value: A,
      pseudonyms: Pseudonyms): Attributes =
    val builder = Attributes.builder()
    write(builder, prefix, schema, value, pseudonyms)
    builder.build()

  /** The name of the type a command's schema describes: `EnterPortalCommand`. */
  def typeName(schema: Schema[?]): String =
    unwrapped(schema) match
      case record: Schema.Record[?] =>
        record.id.name
      case enumeration: Schema.Enum[?] =>
        enumeration.id.name
      case other =>
        other.toString

  /** An event's name and its fields under `prefix`: the cases it is of, through every case that
    * only wraps another enum, or a value shown as one — `Session.SessionStarted` — and the fields
    * of the last.
    */
  def event[A](
      prefix: String,
      schema: Schema[A],
      value: A,
      pseudonyms: Pseudonyms): (String, Attributes) =
    @tailrec
    def descend(schema: Schema[?], value: Any, path: List[String]): (String, Attributes) =
      unwrapped(schema) match
        case enumeration: Schema.Enum[z] =>
          caseOf(enumeration, value) match
            case None =>
              (path.mkString("."), Attributes.empty())
            case Some(matched) =>
              val inner = matched.deconstruct(value.asInstanceOf[z])
              unwrapped(matched.schema) match
                case record: Schema.Record[r]
                    if record.fields.size == 1 && isEnum(record.fields.head.schema) =>
                  val field = record.fields.head
                  descend(field.schema, field.get(inner.asInstanceOf[r]), path :+ matched.id)
                case _ =>
                  val builder = Attributes.builder()
                  write(builder, prefix, matched.schema, inner, pseudonyms)
                  ((path :+ matched.id).mkString("."), builder.build())
        case transform: Schema.Transform[a, b, i] if isEnum(transform.schema) =>
          transform.g(value.asInstanceOf[b]) match
            case Right(underlying) =>
              descend(transform.schema, underlying, path)
            case Left(_) =>
              (path.mkString("."), Attributes.empty())
        case _ =>
          val builder = Attributes.builder()
          write(builder, prefix, schema, value, pseudonyms)
          (path.mkString("."), builder.build())
    descend(schema, value, Nil)
  end event

  private def caseOf[Z](enumeration: Schema.Enum[Z], value: Any): Option[Schema.Case[Z, ?]] =
    enumeration.cases.find(_.deconstructOption(value.asInstanceOf[Z]).isDefined)

  /** Whether `schema` is an enum's, or shows its values as one's. */
  @tailrec
  private def isEnum(schema: Schema[?]): Boolean =
    unwrapped(schema) match
      case _: Schema.Enum[?] =>
        true
      case transform: Schema.Transform[?, ?, ?] =>
        isEnum(transform.schema)
      case _ =>
        false

  private def hasNoFields(schema: Schema[?]): Boolean =
    unwrapped(schema) match
      case record: Schema.Record[?] =>
        record.fields.isEmpty
      case _ =>
        false

  @tailrec
  private def unwrapped(schema: Schema[?]): Schema[?] =
    schema match
      case lazily: Schema.Lazy[?] =>
        unwrapped(lazily.schema)
      case other =>
        other

  private def sensitivityOf(annotations: Chunk[Any]): Option[Sensitivity] = annotations
    .collectFirst { case marked: sensitive =>
      marked.kind
    }

  /** `value` under `key`, its leaves as pseudonyms where `masked` — a field marked [[sensitive]], a
    * type whose schema is, or anything inside either — and as they are elsewhere. Only the leaves
    * are masked: a sensitive answer still shows which case of `AnswerValue` it is, and the same
    * email shows as the same pseudonym whether it is a whole field or inside one.
    */
  private def write(
      builder: AttributesBuilder,
      key: String,
      schema: Schema[?],
      value: Any,
      pseudonyms: Pseudonyms,
      masked: Option[Sensitivity] = None): Unit =
    val sensitivity = sensitivityOf(schema.annotations).orElse(masked)
    def leaf(text: String): Unit = builder.put(
      key,
      sensitivity.fold(shortened(text))(pseudonyms.of(_, text)))
    schema match
      case lazily: Schema.Lazy[?] =>
        write(builder, key, lazily.schema, value, pseudonyms, sensitivity)
      case transform: Schema.Transform[a, b, i] =>
        transform.g(value.asInstanceOf[b]) match
          case Right(underlying) =>
            write(builder, key, transform.schema, underlying, pseudonyms, sensitivity)
          case Left(_) =>
            leaf(String.valueOf(value))
      case optional: Schema.Optional[a] =>
        value
          .asInstanceOf[Option[a]]
          .foreach(present =>
            write(builder, key, optional.schema, present, pseudonyms, sensitivity))
      case record: Schema.Record[r] =>
        record
          .fields
          .foreach: field =>
            write(
              builder,
              s"$key.${field.name}",
              field.schema,
              field.get(value.asInstanceOf[r]),
              pseudonyms,
              sensitivityOf(field.annotations).orElse(sensitivity))
      case enumeration: Schema.Enum[z] =>
        caseOf(enumeration, value) match
          case Some(matched) if hasNoFields(matched.schema) =>
            builder.put(key, matched.id)
          case Some(matched) =>
            builder.put(s"$key.type", matched.id)
            write(
              builder,
              key,
              matched.schema,
              matched.deconstruct(value.asInstanceOf[z]),
              pseudonyms,
              sensitivity)
          case None =>
            leaf(String.valueOf(value))
      case sequence: Schema.Sequence[col, elem, i] =>
        items(
          builder,
          key,
          sequence.elementSchema,
          sequence.toChunk(value.asInstanceOf[col]),
          pseudonyms,
          sensitivity)
      case set: Schema.Set[a] =>
        items(builder, key, set.elementSchema, value.asInstanceOf[Set[a]], pseudonyms, sensitivity)
      case _: Schema.Primitive[?] =>
        value match
          case () =>
            ()
          case other =>
            leaf(String.valueOf(other))
      case _ =>
        leaf(String.valueOf(value))
    end match
  end write

  private def shortened(text: String): String =
    if text.length <= MaxText then
      text
    else
      s"${text.take(MaxText)}… (${text.length} characters)"

  private def items(
      builder: AttributesBuilder,
      key: String,
      schema: Schema[?],
      values: Iterable[Any],
      pseudonyms: Pseudonyms,
      masked: Option[Sensitivity]): Unit = values
    .take(MaxItems)
    .zipWithIndex
    .foreach((item, index) => write(builder, s"$key.$index", schema, item, pseudonyms, masked))
end SpanPayload
