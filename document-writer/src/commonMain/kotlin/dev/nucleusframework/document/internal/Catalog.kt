package dev.nucleusframework.document.internal

import dev.nucleusframework.document.FieldFaces
import dev.nucleusframework.document.PageContent
import dev.nucleusframework.document.PdfConformanceException
import dev.nucleusframework.document.PdfContentRef
import dev.nucleusframework.document.PdfDate
import dev.nucleusframework.document.PdfDocumentMetadata
import dev.nucleusframework.document.PdfField
import dev.nucleusframework.document.PdfLabelStyle
import dev.nucleusframework.document.PdfOutlineScope
import dev.nucleusframework.document.PdfStructureScope
import dev.nucleusframework.document.PdfTarget
import dev.nucleusframework.document.PdfViewing
import dev.nucleusframework.document.PdfWriterOptions
import dev.nucleusframework.document.Widget
import dev.nucleusframework.document.writeForm

/** Everything of a document that is not on a page: page tree, navigation, structure, metadata. */
@Suppress("TooManyFunctions") // One per part of the catalog.
internal class Catalog(
    private val file: PdfFile,
    private val options: PdfWriterOptions,
) {
    class Label(
        val style: PdfLabelStyle?,
        val prefix: String,
        val firstNumber: Int,
    )

    val outline = ArrayList<PdfOutlineScope.Entry>()
    val destinations = HashMap<String, PdfTarget.Page>()
    val labels = HashMap<Int, Label>()
    val attachments = ArrayList<Pair<String, Int>>()
    val structure = PdfStructureScope.Element("Document", null, null)

    private val pageIds = ArrayList<Int>()
    private val front = Part()
    private val body = Part()

    // The structure's parent tree: a page's marked contents, or a link
    private val parents = ArrayList<Any>()

    // Fields other than radio buttons, and the groups of these
    private val fields = ArrayList<Int>()
    private val fieldNames = HashSet<String>()
    private val radioGroups = LinkedHashMap<String, RadioGroup>()

    private class RadioGroup(
        val id: Int,
        val first: PdfField.RadioButton,
    ) {
        val options = LinkedHashMap<String, Int>()
        var selected: String? = null
    }

    // What links say of their targets, checked at the end
    private var furthestPage = -1
    private val namesUsed = LinkedHashSet<String>()

    /** The object of page [index], existing or not yet: links may lead further. */
    fun pageId(index: Int): Int {
        while (pageIds.size <= index) pageIds += file.newId()
        return pageIds[index]
    }

    /** Pages in their order, and the branches of the page tree they are on. */
    private class Part {
        val pages = ArrayList<Int>()
        val branches = ArrayList<Int>()
    }

    /** Puts page [index] after those of its part, and gives its branch of the page tree. */
    fun place(
        index: Int,
        isFront: Boolean,
    ): Int {
        val part = if (isFront) front else body
        if (part.pages.size % BRANCH == 0) part.branches += file.newId()
        part.pages += index
        return part.branches.last()
    }

    fun links(page: PageContent) {
        for (link in page.links) {
            note(link.target)
            val parent = parents.size
            if (options.tagged) parents += link.ref
            file.put(link.ref.annotation) {
                val r = link.rectangle
                ascii("<</Type/Annot/Subtype/Link/F 4/Border[0 0 0]/P ").ref(page.id).ascii("/Rect[")
                number(r.left)
                    .space()
                    .number(r.bottom)
                    .space()
                    .number(r.right)
                    .space()
                    .number(r.top)
                    .ascii("]")
                target(link.target)
                val description = link.description ?: (link.target as? PdfTarget.Uri)?.uri
                if (description != null) ascii("/Contents").text(description)
                if (options.tagged) ascii("/StructParent ").int(parent)
                ascii(">>")
            }
        }
    }

    /** Throws when [field] clashes with those there are, [others] of the same page included. */
    fun checkField(
        field: PdfField,
        others: List<Widget>,
    ) {
        require(signatureField == 0 || field.name != SIGNATURE_NAME) { "'$SIGNATURE_NAME' is the signature's field" }
        val sameName = others.map { it.field }.filter { it.name == field.name }
        val group = radioGroups[field.name]
        if (field !is PdfField.RadioButton) {
            require(
                field.name !in fieldNames && group == null && sameName.isEmpty(),
            ) { "Two fields are named '${field.name}'" }
            return
        }
        require(
            field.name !in fieldNames &&
                sameName.all {
                    it is PdfField.RadioButton
                },
        ) { "Two fields are named '${field.name}'" }
        val buttons = sameName.filterIsInstance<PdfField.RadioButton>()
        require(buttons.none { it.option == field.option } && group?.options?.contains(field.option) != true) {
            "The group '${field.name}' already has the option '${field.option}'"
        }
        require(!field.selected || group?.selected == null && buttons.none { it.selected }) {
            "The group '${field.name}' already has a selected option"
        }
    }

    /** The field that holds the signature, on the first page though it does not show; 0 without one. */
    private val signatureField = if (options.signature != null) file.newId() else 0

    fun signatureField(pageIndex: Int): Int = if (pageIndex == 0) signatureField else 0

    private fun writeSignatureField(signature: Int) {
        file.put(signatureField) {
            ascii("<</Type/Annot/Subtype/Widget/F 132/Rect[0 0 0 0]/P ").ref(pageIds[0])
            ascii("/FT/Sig/T")
                .text(SIGNATURE_NAME)
                .ascii("/V ")
                .ref(signature)
                .ascii(">>")
        }
    }

    fun widgets(page: PageContent) {
        for (widget in page.widgets) {
            for ((_, face) in widget.faces) writeForm(file, face)
            val field = widget.field
            val group =
                (field as? PdfField.RadioButton)?.let { button ->
                    radioGroups.getOrPut(button.name) { RadioGroup(file.newId(), button) }.also {
                        it.options[button.option] = widget.id
                        if (button.selected) it.selected = button.option
                    }
                }
            if (group == null) {
                fields += widget.id
                fieldNames += field.name
            }
            val parent = parents.size
            if (options.tagged) parents += widget.ref
            file.put(widget.id) {
                val r = widget.rectangle
                if (options.tagged) ascii("<</StructParent ").int(parent) else ascii("<<")
                ascii("/Type/Annot/Subtype/Widget/F 4/P ").ref(page.id).ascii("/Rect[")
                number(r.left)
                    .space()
                    .number(r.bottom)
                    .space()
                    .number(r.right)
                    .space()
                    .number(r.top)
                    .ascii("]")
                if (group == null) ascii("/T").text(field.name.wellFormed()) else ascii("/Parent ").ref(group.id)
                field.description?.let { ascii("/TU").text(it.wellFormed()) }
                FieldFaces.entries(field, this)
                faces(widget, this)
                ascii(">>")
            }
        }
    }

    private fun faces(
        widget: Widget,
        out: Bytes,
    ) {
        val single = widget.faces.singleOrNull()
        if (single != null) {
            out.ascii("/AP<</N ").ref(single.second.id).ascii(">>")
            return
        }
        val button = widget.field as? PdfField.RadioButton
        out.ascii("/AP<</N<<")
        // A radio button's state is named for its option
        for ((state, face) in widget.faces) {
            out.name(if (state == "On" && button != null) button.option.wellFormed() else state).space().ref(face.id)
        }
        out.ascii(">>>>")
        if (button != null) out.ascii("/AS").name(if (button.selected) button.option.wellFormed() else "Off")
    }

    /** The form: its fields, and the font readers fill them in with. */
    private fun writeForm(): Int {
        for ((name, group) in radioGroups) {
            file.put(group.id) {
                // Radio, and one is always on once chosen
                ascii("<</FT/Btn/Ff ").int(RADIO or group.first.commonFlags).ascii("/T").text(name.wellFormed())
                group.first.description?.let { ascii("/TU").text(it.wellFormed()) }
                ascii("/V").name(group.selected?.wellFormed() ?: "Off").ascii("/Kids[")
                for (id in group.options.values) ref(id).space()
                ascii("]>>")
            }
        }
        return file.put {
            ascii("<</Fields[")
            for (id in fields + radioGroups.values.map { it.id }) ref(id).space()
            if (signatureField != 0) ref(signatureField).ascii("]/SigFlags 3") else ascii("]")
            if (fields.isEmpty() && radioGroups.isEmpty()) {
                ascii(">>")
                return@put
            }
            ascii("/DA(/Helv 0 Tf 0 g)/DR<</Font<</Helv<</Type/Font/Subtype/Type1/BaseFont/Helvetica")
            ascii("/Encoding/WinAnsiEncoding>>>>>>>>")
        }
    }

    fun structureParents(
        page: PageContent,
        out: Bytes,
    ) {
        if (!options.tagged || page.contentCount == 0) return
        page.structureIndex = parents.size
        parents += page
        out.ascii("/StructParents ").int(page.structureIndex)
    }

    private fun note(target: PdfTarget) {
        when (target) {
            is PdfTarget.Page -> furthestPage = maxOf(furthestPage, target.index)
            is PdfTarget.Named -> namesUsed += target.name
            is PdfTarget.Uri -> Unit
        }
    }

    private fun Bytes.target(target: PdfTarget) {
        when (target) {
            is PdfTarget.Page -> ascii("/Dest").destination(target)
            is PdfTarget.Named -> ascii("/Dest").text(target.name)
            is PdfTarget.Uri -> ascii("/A<</S/URI/URI").text(target.uri).ascii(">>")
        }
    }

    private fun Bytes.destination(target: PdfTarget.Page): Bytes {
        byte('['.code).ref(pageId(target.index))
        val top = target.top ?: return ascii("/Fit]")
        return ascii("/XYZ null ").number(top).ascii(" null]")
    }

    fun attach(
        name: String,
        bytes: ByteArray,
        mimeType: String,
        description: String?,
        modified: PdfDate?,
    ) {
        val data = file.newId()
        val parameters =
            file.put {
                ascii("<</Size ").int(bytes.size)
                if (modified != null) ascii("/ModDate").text(modified.pdf)
                ascii(">>")
            }
        file.stream(
            data,
            bytes,
        ) { ascii("/Type/EmbeddedFile/Subtype").name(mimeType).ascii("/Params ").ref(parameters) }
        attachments += name to
            file.put {
                ascii("<</Type/Filespec/F").text(name).ascii("/UF").text(name)
                if (description != null) ascii("/Desc").text(description)
                ascii("/AFRelationship/Unspecified/EF<</F ")
                    .ref(data)
                    .ascii("/UF ")
                    .ref(data)
                    .ascii(">>>>")
            }
    }

    // ------------------------------------------------------------ the end

    /** Throws for what would make a broken or non-conforming file; writes nothing. */
    @Suppress("ThrowsCount", "CyclomaticComplexMethod") // Each rule says what it wants.
    fun check(
        pages: List<PageContent>,
        metadata: PdfDocumentMetadata,
    ) {
        fun visit(entries: List<PdfOutlineScope.Entry>) {
            for (e in entries) {
                e.target?.let(::note)
                visit(e.children)
            }
        }
        visit(outline)
        val last =
            maxOf(furthestPage, destinations.values.maxOfOrNull { it.index } ?: -1, labels.keys.maxOrNull() ?: -1)
        check(last < pages.size) {
            "A link, outline entry, name or label is for page $last, but the document has ${pages.size}"
        }
        val unknown = namesUsed.firstOrNull { it !in destinations }
        check(unknown == null) { "A link or outline entry leads to '$unknown', which nothing names" }
        if (!options.universalAccessibility) return
        if (metadata.title.isNullOrBlank()) throw PdfConformanceException("PDF/UA needs a title")
        if (metadata.language == null) throw PdfConformanceException("PDF/UA needs the document's language")
        if (structure.children.isEmpty()) throw PdfConformanceException("PDF/UA needs a structure")
        for ((index, page) in pages.withIndex()) {
            if (page.links.any {
                    !it.ref.isPlaced
                }
            ) {
                throw PdfConformanceException("PDF/UA needs page $index's links in the structure")
            }
            if (page.widgets.any { !it.ref.isPlaced || it.field.description.isNullOrBlank() }) {
                throw PdfConformanceException("PDF/UA needs page $index's fields described, and in the structure")
            }
            if (page.links.any { it.description == null && it.target !is PdfTarget.Uri }) {
                throw PdfConformanceException("PDF/UA needs a description on page $index's links")
            }
        }
    }

    @Suppress("CyclomaticComplexMethod") // One entry of the catalog after the other.
    fun finish(
        order: List<Int>,
        metadata: PdfDocumentMetadata,
        viewing: PdfViewing,
    ) {
        val pageRoot = pageTree(order)
        val outlineRoot = if (outline.isEmpty()) 0 else writeOutline()
        val structureRoot = if (options.tagged) writeStructure() else 0
        val names = names()
        val form = if (fields.isEmpty() && radioGroups.isEmpty() && signatureField == 0) 0 else writeForm()
        val labelRoot = if (labels.isEmpty()) 0 else writeLabels()
        val xmp = file.newId()
        // Not compressed: programs that know nothing of PDF look for it
        val packet = Xmp.packet(metadata, options)
        file.stream(xmp, packet, filter = "") { ascii("/Type/Metadata/Subtype/XML") }
        val profile = if (options.conformance != null) outputIntent() else 0
        val root = file.newId()
        val catalog =
            Bytes().apply {
                ascii("<</Type/Catalog/Pages ").ref(pageRoot).ascii("/Metadata ").ref(xmp)
                if (outlineRoot != 0) ascii("/Outlines ").ref(outlineRoot)
                if (structureRoot != 0) ascii("/StructTreeRoot ").ref(structureRoot).ascii("/MarkInfo<</Marked true>>")
                bytes(names)
                if (form != 0) ascii("/AcroForm ").ref(form)
                if (labelRoot != 0) ascii("/PageLabels ").ref(labelRoot)
                if (profile != 0) ascii("/OutputIntents[").ref(profile).ascii("]")
                metadata.language?.let { file.secret(ascii("/Lang"), it) }
                viewing.layout?.let { ascii("/PageLayout/").ascii(it.pdfName) }
                if (viewing.showOutline && outlineRoot != 0) ascii("/PageMode/UseOutlines")
                // Revision 6 came to PDF 1.7 as an extension, before PDF 2.0
                if (file.isEncrypted) ascii("/Extensions<</ADBE<</BaseVersion/1.7/ExtensionLevel 8>>>>")
                ascii("/ViewerPreferences<<")
                if (viewing.rightToLeft) ascii("/Direction/R2L")
                if (!metadata.title.isNullOrBlank()) ascii("/DisplayDocTitle true")
                ascii(">>>>")
            }
        file.putCatalog(root, catalog)
        val signature = options.signature?.let { it to file.newId() }
        signature?.let { (_, id) -> writeSignatureField(id) }
        file.finish(root, writeInformation(metadata), signature)
    }

    private fun writeInformation(metadata: PdfDocumentMetadata): Int =
        file.put {
            ascii("<<")
            metadata.title?.let { ascii("/Title").text(it) }
            metadata.author?.let { ascii("/Author").text(it) }
            metadata.subject?.let { ascii("/Subject").text(it) }
            if (metadata.keywords.isNotEmpty()) ascii("/Keywords").text(metadata.keywords.joinToString(", "))
            metadata.creator?.let { ascii("/Creator").text(it) }
            ascii("/Producer").text(Xmp.PRODUCER)
            metadata.creationDate?.let { ascii("/CreationDate").text(it.pdf).ascii("/ModDate").text(it.pdf) }
            ascii(">>")
        }

    /** Branches of [BRANCH] pages, then branches of branches: readers find a page in a few steps. */
    private fun pageTree(order: List<Int>): Int {
        // Pages know their branch: those out of [order] are left in no branch, and branches follow it
        val pages = front.pages + body.pages
        val branches =
            front.pages.indices.map { front.branches[it / BRANCH] } +
                body.pages.indices.map { body.branches[it / BRANCH] }
        val kept = LinkedHashMap<Int, ArrayList<Int>>()
        for (place in order) kept.getOrPut(branches[place]) { ArrayList() } += pageIds[pages[place]]
        var level = kept.keys.toList()
        var children: List<List<Int>> = kept.values.toList()
        var counts = children.map { it.size }
        while (level.size > 1) {
            val parents = List((level.size + BRANCH - 1) / BRANCH) { file.newId() }
            for (i in level.indices) branch(level[i], children[i], counts[i], parents[i / BRANCH])
            children = level.chunked(BRANCH)
            counts = counts.chunked(BRANCH) { it.sum() }
            level = parents
        }
        branch(level[0], children[0], counts[0], 0)
        return level[0]
    }

    private fun branch(
        id: Int,
        children: List<Int>,
        count: Int,
        parent: Int,
    ) {
        file.put(id) {
            ascii("<</Type/Pages/Count ").int(count)
            if (parent != 0) ascii("/Parent ").ref(parent)
            ascii("/Kids[")
            for (c in children) ref(c).space()
            ascii("]>>")
        }
    }

    private fun writeOutline(): Int {
        val root = file.newId()

        /** Writes [entries] under [parent]: the first, the last, and how many show when it is open. */
        fun write(
            entries: List<PdfOutlineScope.Entry>,
            parent: Int,
        ): Triple<Int, Int, Int> {
            val ids = entries.map { file.newId() }
            var shown = entries.size
            entries.forEachIndexed { i, entry ->
                val under = if (entry.children.isEmpty()) null else write(entry.children, ids[i])
                if (under != null && entry.expanded) shown += under.third
                file.put(ids[i]) {
                    ascii("<</Title").text(entry.title).ascii("/Parent ").ref(parent)
                    if (i > 0) ascii("/Prev ").ref(ids[i - 1])
                    if (i < ids.lastIndex) ascii("/Next ").ref(ids[i + 1])
                    if (under != null) {
                        ascii("/First ").ref(under.first).ascii("/Last ").ref(under.second)
                        ascii("/Count ").int(if (entry.expanded) under.third else -under.third)
                    }
                    entry.target?.let { target(it) }
                    ascii(">>")
                }
            }
            return Triple(ids.first(), ids.last(), shown)
        }
        val (first, last, shown) = write(outline, root)
        file.put(root) {
            ascii(
                "<</Type/Outlines/First ",
            ).ref(first).ascii("/Last ").ref(last).ascii("/Count ").int(shown).ascii(">>")
        }
        return root
    }

    private fun names(): Bytes {
        val out = Bytes()
        if (destinations.isEmpty() && attachments.isEmpty()) return out
        out.ascii("/Names<<")
        if (destinations.isNotEmpty()) {
            val tree = nameTree(destinations.entries.map { (name, target) -> name to Bytes().destination(target) })
            out.ascii("/Dests ").ref(tree)
        }
        if (attachments.isNotEmpty()) {
            out.ascii("/EmbeddedFiles ").ref(nameTree(attachments.map { (name, id) -> name to Bytes().ref(id) }))
        }
        out.ascii(">>")
        if (attachments.isNotEmpty() && options.conformance != null) {
            out.ascii("/AF[")
            for ((_, id) in attachments) out.ref(id).space()
            out.ascii("]")
        }
        return out
    }

    /** Leaves of [LEAF] names under one root, sorted by the bytes a reader compares. */
    private fun nameTree(entries: List<Pair<String, Bytes>>): Int {
        val sorted = entries.sortedWith { a, b -> compareBytes(Bytes.textBytes(a.first), Bytes.textBytes(b.first)) }
        val leaves =
            sorted.chunked(LEAF).map { leaf ->
                file.put {
                    ascii("<</Limits[").text(leaf.first().first).text(leaf.last().first).ascii("]/Names[")
                    for ((name, value) in leaf) text(name).bytes(value).space()
                    ascii("]>>")
                }
            }
        return file.put {
            ascii("<</Kids[")
            for (l in leaves) ref(l).space()
            ascii("]>>")
        }
    }

    private fun compareBytes(
        a: ByteArray,
        b: ByteArray,
    ): Int {
        for (i in 0 until minOf(a.size, b.size)) {
            val order = (a[i].toInt() and BYTE) - (b[i].toInt() and BYTE)
            if (order != 0) return order
        }
        return a.size - b.size
    }

    private fun writeLabels(): Int =
        file.put {
            ascii("<</Nums[")
            // The format wants a label for the first page
            val all = if (0 in labels) labels else labels + (0 to Label(PdfLabelStyle.DECIMAL, "", 1))
            for ((page, label) in all.entries.sortedBy { it.key }) {
                int(page).ascii("<<")
                label.style?.let { ascii("/S/").ascii(it.code) }
                if (label.prefix.isNotEmpty()) ascii("/P").text(label.prefix)
                if (label.firstNumber != 1) ascii("/St ").int(label.firstNumber)
                ascii(">>")
            }
            ascii("]>>")
        }

    private fun writeStructure(): Int {
        val root = file.newId()
        val placed = HashMap<PageContent, HashMap<Int, Int>>()

        fun write(
            element: PdfStructureScope.Element,
            parent: Int,
        ) {
            element.id = file.newId()
            for (child in element.children) {
                when (child) {
                    is PdfStructureScope.Element -> write(child, element.id)
                    is PdfContentRef -> {
                        child.parent = element.id
                        if (child.number >= 0) placed.getOrPut(child.page) { HashMap() }[child.number] = element.id
                    }
                }
            }
            file.put(element.id) { element(element, parent) }
        }
        write(structure, root)
        val tree =
            file.put {
                ascii("<</Nums[")
                parents.forEachIndexed { i, owner ->
                    if (owner is PageContent) {
                        val elements = placed[owner].orEmpty()
                        int(i).ascii("[")
                        for (n in 0 until owner.contentCount) elements[n]?.let { ref(it).space() } ?: ascii("null ")
                        ascii("]")
                    } else {
                        val link = owner as PdfContentRef
                        if (link.parent != 0) int(i).space().ref(link.parent).space()
                    }
                }
                ascii("]>>")
            }
        file.put(root) {
            ascii("<</Type/StructTreeRoot/K ").ref(structure.id).ascii("/ParentTree ").ref(tree)
            ascii("/ParentTreeNextKey ").int(parents.size).ascii(">>")
        }
        return root
    }

    private fun Bytes.element(
        element: PdfStructureScope.Element,
        parent: Int,
    ) {
        ascii("<</Type/StructElem/S/").ascii(element.role).ascii("/P ").ref(parent)
        element.alternative?.let { ascii("/Alt").text(it.wellFormed()) }
        element.language?.let { ascii("/Lang").text(it) }
        // Notes must have an identifier, and heading cells say what they head
        if (element.role == "Note") ascii("/ID").text("note${element.id}")
        if (element.role == "TH") ascii("/A<</O/Table/Scope/Column>>")
        ascii("/K[")
        for (child in element.children) {
            when (child) {
                is PdfStructureScope.Element -> ref(child.id).space()
                is PdfContentRef ->
                    if (child.number >= 0) {
                        ascii("<</Type/MCR/Pg ")
                            .ref(child.page.id)
                            .ascii("/MCID ")
                            .int(child.number)
                            .ascii(">>")
                    } else {
                        ascii("<</Type/OBJR/Pg ")
                            .ref(child.page.id)
                            .ascii("/Obj ")
                            .ref(child.annotation)
                            .ascii(">>")
                    }
            }
        }
        ascii("]>>")
    }

    private fun outputIntent(): Int {
        val profile = file.newId()
        file.stream(profile, SrgbProfile.bytes) { ascii("/N 3") }
        return file.put {
            ascii("<</Type/OutputIntent/S/GTS_PDFA1/OutputConditionIdentifier(sRGB)/Info(sRGB)/DestOutputProfile ")
            ref(profile).ascii(">>")
        }
    }

    private companion object {
        const val SIGNATURE_NAME = "Signature1"
        const val BRANCH = 32
        const val RADIO = (1 shl 15) or (1 shl 14)
        const val LEAF = 64
        const val BYTE = 0xFF
    }
}
