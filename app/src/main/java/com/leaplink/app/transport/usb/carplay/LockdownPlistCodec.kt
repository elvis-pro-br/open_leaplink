package com.leaplink.app.transport.usb.carplay

import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.ByteArrayInputStream
import java.io.StringReader
import java.nio.charset.StandardCharsets
import java.util.Base64
import javax.xml.parsers.DocumentBuilder
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Codifica e decodifica o XML plist das mensagens de lockdown.
 *
 * Separado do canal ([LockdownPlistChannel]) de propósito: o codec é função pura
 * de bytes para valor, então **dá para testar sozinho** — e as proteções abaixo
 * são exatamente o tipo de coisa que precisa de teste.
 *
 * ## Por que DOM e não pull parser
 *
 * O upstream usa `android.util.Xml.newPullParser()`. No LeapLink isso tornaria o
 * codec intestável: não há Robolectric no projeto e `unitTests.isReturnDefaultValues`
 * faz `android.util.Xml` devolver `null` em teste JVM. `javax.xml` existe igual
 * no Android e na JVM, sem dependência nova.
 *
 * ## A armadilha que a troca trouxe, e como está fechada
 *
 * Toda resposta de lockdown vem com o DOCTYPE da Apple:
 *
 * ```
 * <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN"
 *   "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
 * ```
 *
 * O pull parser do upstream desligava isso com `FEATURE_PROCESS_DOCDECL=false`.
 * O DOM, por padrão, **buscaria a DTD na rede** — dentro do carro, a cada
 * mensagem, com o celular como única rota. Pior: abriria a porta clássica de
 * entidade externa. Não dá para simplesmente proibir DOCTYPE, porque o plist
 * legítimo tem um.
 *
 * O fechamento é em camadas, e a última é a que garante: as features de
 * entidade externa e de carregar DTD são desligadas quando o parser as suporta
 * (no Android nem todas existem, daí o `runCatching` em cada uma), e **sempre**
 * é instalado um [org.xml.sax.EntityResolver] que devolve vazio para qualquer
 * entidade. Mesmo que nenhuma feature pegue, nada é buscado.
 *
 * Portado do xcertplay (`transport/LockdownPlistChannel.kt`, GPL-3.0), com o
 * parser reescrito sobre DOM e as proteções estruturais preservadas.
 */
object LockdownPlistCodec {

    /** Profundidade máxima de aninhamento aceita. */
    const val MAXIMUM_NESTING = 64

    /** Máximo de entradas num dicionário. */
    const val MAXIMUM_DICTIONARY_ENTRIES = 1_024

    private const val DOCTYPE =
        "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" " +
            "\"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">"

    /** Serializa o dicionário raiz como XML plist. */
    fun encode(message: LockdownPlistValue.Dictionary): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
        append(DOCTYPE)
        append("<plist version=\"1.0\">")
        appendValue(message, 0)
        append("</plist>")
    }

    /**
     * Interpreta um XML plist e devolve o dicionário raiz.
     *
     * @throws CarPlayUsbException.Protocol para qualquer XML que não seja um
     *   plist com exatamente um `<dict>` na raiz, ou que estoure os limites.
     */
    fun decode(xml: ByteArray): LockdownPlistValue.Dictionary {
        val document = try {
            newDocumentBuilder().parse(InputSource(ByteArrayInputStream(xml)))
        } catch (error: Exception) {
            throw CarPlayUsbException.Protocol(
                "XML de plist inválido: ${error.message ?: error.javaClass.simpleName}",
            )
        }
        return decodeDocument(document)
    }

    /** Conveniência para teste e para quem já tem a string. */
    fun decode(xml: String): LockdownPlistValue.Dictionary {
        val document = try {
            newDocumentBuilder().parse(InputSource(StringReader(xml)))
        } catch (error: Exception) {
            throw CarPlayUsbException.Protocol(
                "XML de plist inválido: ${error.message ?: error.javaClass.simpleName}",
            )
        }
        return decodeDocument(document)
    }

    private fun decodeDocument(document: Document): LockdownPlistValue.Dictionary {
        document.documentElement?.normalize()
        val root = document.documentElement
            ?: throw CarPlayUsbException.Protocol("plist sem elemento raiz")
        if (root.tagName != "plist") {
            throw CarPlayUsbException.Protocol("a raiz do plist tem de ser <plist>")
        }
        val children = elementChildren(root)
        if (children.size != 1) {
            throw CarPlayUsbException.Protocol("o plist tem de conter exatamente um valor raiz")
        }
        val value = decodeValue(children.single(), depth = 0)
        return value as? LockdownPlistValue.Dictionary
            ?: throw CarPlayUsbException.Protocol("o valor raiz do plist tem de ser <dict>")
    }

    private fun decodeValue(element: Element, depth: Int): LockdownPlistValue {
        if (depth > MAXIMUM_NESTING) {
            throw CarPlayUsbException.Protocol("aninhamento do plist passa de $MAXIMUM_NESTING")
        }
        return when (element.tagName) {
            "dict" -> decodeDictionary(element, depth)
            "string" -> LockdownPlistValue.Text(simpleText(element))
            "integer" -> LockdownPlistValue.Integer(
                simpleText(element).trim().toLongOrNull()
                    ?: throw CarPlayUsbException.Protocol("inteiro de plist inválido"),
            )
            "true" -> {
                requireEmpty(element)
                LockdownPlistValue.Boolean(true)
            }
            "false" -> {
                requireEmpty(element)
                LockdownPlistValue.Boolean(false)
            }
            "data" -> {
                val encoded = simpleText(element).filterNot(Char::isWhitespace)
                val bytes = try {
                    if (encoded.isEmpty()) ByteArray(0) else Base64.getDecoder().decode(encoded)
                } catch (_: IllegalArgumentException) {
                    throw CarPlayUsbException.Protocol("base64 inválido em <data> do plist")
                }
                LockdownPlistValue.Data(bytes)
            }
            else -> throw CarPlayUsbException.Protocol(
                "valor de plist não suportado <${element.tagName}>",
            )
        }
    }

    private fun decodeDictionary(element: Element, depth: Int): LockdownPlistValue.Dictionary {
        val children = elementChildren(element)
        if (children.size % 2 != 0) {
            throw CarPlayUsbException.Protocol("dicionário de plist com chave sem valor")
        }
        val entries = LinkedHashMap<String, LockdownPlistValue>()
        var index = 0
        while (index < children.size) {
            val keyElement = children[index]
            if (keyElement.tagName != "key") {
                throw CarPlayUsbException.Protocol("dicionário de plist inválido")
            }
            if (entries.size == MAXIMUM_DICTIONARY_ENTRIES) {
                throw CarPlayUsbException.Protocol(
                    "dicionário de plist passa de $MAXIMUM_DICTIONARY_ENTRIES entradas",
                )
            }
            val key = simpleText(keyElement)
            if (entries.containsKey(key)) {
                throw CarPlayUsbException.Protocol("chave de plist duplicada '$key'")
            }
            entries[key] = decodeValue(children[index + 1], depth + 1)
            index += 2
        }
        return LockdownPlistValue.Dictionary(entries)
    }

    /** Só os filhos que são elementos; texto entre eles tem de ser branco. */
    private fun elementChildren(element: Element): List<Element> {
        val result = mutableListOf<Element>()
        var node: Node? = element.firstChild
        while (node != null) {
            when (node.nodeType) {
                Node.ELEMENT_NODE -> result += node as Element
                Node.TEXT_NODE, Node.CDATA_SECTION_NODE ->
                    if (!node.nodeValue.orEmpty().isBlank()) {
                        throw CarPlayUsbException.Protocol(
                            "texto inesperado dentro de <${element.tagName}>",
                        )
                    }
                Node.COMMENT_NODE -> Unit
                else -> throw CarPlayUsbException.Protocol(
                    "nó inesperado dentro de <${element.tagName}>",
                )
            }
            node = node.nextSibling
        }
        return result
    }

    /** Texto de um elemento folha; elemento aninhado aqui é erro. */
    private fun simpleText(element: Element): String {
        val text = StringBuilder()
        var node: Node? = element.firstChild
        while (node != null) {
            when (node.nodeType) {
                Node.TEXT_NODE, Node.CDATA_SECTION_NODE -> text.append(node.nodeValue.orEmpty())
                Node.ENTITY_REFERENCE_NODE -> text.append(node.textContent.orEmpty())
                Node.COMMENT_NODE -> Unit
                Node.ELEMENT_NODE -> throw CarPlayUsbException.Protocol(
                    "<${element.tagName}> do plist não pode conter elementos",
                )
                else -> throw CarPlayUsbException.Protocol(
                    "nó inesperado dentro de <${element.tagName}>",
                )
            }
            node = node.nextSibling
        }
        return text.toString()
    }

    private fun requireEmpty(element: Element) {
        if (elementChildren(element).isNotEmpty() || element.textContent.orEmpty().isNotBlank()) {
            throw CarPlayUsbException.Protocol("<${element.tagName}> do plist tem de ser vazio")
        }
    }

    /**
     * Fábrica endurecida. Ver "a armadilha" no KDoc da classe: cada feature é
     * tentada e pode não existir, mas o resolvedor de entidades é sempre posto.
     */
    private fun newDocumentBuilder(): DocumentBuilder {
        val factory = DocumentBuilderFactory.newInstance()
        for (feature in DISABLED_FEATURES) {
            runCatching { factory.setFeature(feature, false) }
        }
        runCatching { factory.isXIncludeAware = false }
        runCatching { factory.isExpandEntityReferences = false }
        factory.isValidating = false
        factory.isNamespaceAware = false
        return factory.newDocumentBuilder().apply {
            // A garantia final: nada é buscado, venha de onde vier.
            setEntityResolver { _, _ -> InputSource(StringReader("")) }
            setErrorHandler(null)
        }
    }

    private val DISABLED_FEATURES = listOf(
        "http://xml.org/sax/features/external-general-entities",
        "http://xml.org/sax/features/external-parameter-entities",
        "http://apache.org/xml/features/nonvalidating/load-external-dtd",
    )

    private fun StringBuilder.appendValue(value: LockdownPlistValue, depth: Int) {
        if (depth > MAXIMUM_NESTING) {
            throw CarPlayUsbException.Protocol("aninhamento do plist passa de $MAXIMUM_NESTING")
        }
        when (value) {
            is LockdownPlistValue.Dictionary -> {
                if (value.entries.size > MAXIMUM_DICTIONARY_ENTRIES) {
                    throw CarPlayUsbException.Protocol(
                        "dicionário de plist passa de $MAXIMUM_DICTIONARY_ENTRIES entradas",
                    )
                }
                append("<dict>")
                value.entries.forEach { (key, entryValue) ->
                    append("<key>").appendEscaped(key).append("</key>")
                    appendValue(entryValue, depth + 1)
                }
                append("</dict>")
            }
            is LockdownPlistValue.Text ->
                append("<string>").appendEscaped(value.value).append("</string>")
            is LockdownPlistValue.Integer ->
                append("<integer>").append(value.value).append("</integer>")
            is LockdownPlistValue.Boolean -> append(if (value.value) "<true/>" else "<false/>")
            is LockdownPlistValue.Data ->
                append("<data>").append(Base64.getEncoder().encodeToString(value.bytes))
                    .append("</data>")
        }
    }

    private fun StringBuilder.appendEscaped(value: String): StringBuilder = apply {
        value.forEach { character ->
            append(
                when (character) {
                    '&' -> "&amp;"
                    '<' -> "&lt;"
                    '>' -> "&gt;"
                    '"' -> "&quot;"
                    '\'' -> "&apos;"
                    else -> character.toString()
                },
            )
        }
    }

    /** Bytes UTF-8 do XML, que é o que o enquadramento manda no cabo. */
    fun encodeToBytes(message: LockdownPlistValue.Dictionary): ByteArray =
        encode(message).toByteArray(StandardCharsets.UTF_8)
}
