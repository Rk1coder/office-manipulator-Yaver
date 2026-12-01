package com.officemanipulator.service;

import com.officemanipulator.claude.AgentOrchestrator;
import com.officemanipulator.claude.dto.OrchestratorResult;
import com.officemanipulator.domain.*;
import com.officemanipulator.event.JobStatusEvent;
import com.officemanipulator.preview.PreviewData;
import com.officemanipulator.preview.PreviewService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.officemanipulator.storage.FileStorageService;
import com.officemanipulator.validator.FileValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class DocumentEditService {

    private static final Logger log = LoggerFactory.getLogger(DocumentEditService.class);

    private final JobRepository jobRepository;
    private final AgentOrchestrator orchestrator;
    private final PreviewService previewService;
    private final FileValidator validator;
    private final FileStorageService storageService;
    private final BudgetService budgetService;
    private final ApplicationEventPublisher eventPublisher;
    private final ObjectMapper objectMapper;
    private final DirectPatchService directPatchService;
    private final JobCancellationRegistry cancellationRegistry;
    private final java.util.Optional<com.officemanipulator.office.DocumentConversionService> conversionService;

    @Value("${app.storage.file-ttl-hours:72}")
    private long fileTtlHours;

    /** Generation is the last step of a request's job chain; drop its in-memory LLM override then. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.officemanipulator.config.LlmClientProvider llm;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private GeminiImageService imageService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.officemanipulator.preview.DoclingClient docling;

    @org.springframework.beans.factory.annotation.Autowired
    public DocumentEditService(
            JobRepository jobRepository,
            AgentOrchestrator orchestrator,
            PreviewService previewService,
            FileValidator validator,
            FileStorageService storageService,
            BudgetService budgetService,
            ApplicationEventPublisher eventPublisher,
            ObjectMapper objectMapper,
            DirectPatchService directPatchService,
            JobCancellationRegistry cancellationRegistry,
            java.util.Optional<com.officemanipulator.office.DocumentConversionService> conversionService
    ) {
        this.jobRepository  = jobRepository;
        this.orchestrator   = orchestrator;
        this.previewService = previewService;
        this.validator      = validator;
        this.storageService = storageService;
        this.budgetService  = budgetService;
        this.eventPublisher = eventPublisher;
        this.objectMapper   = objectMapper;
        this.directPatchService = directPatchService;
        this.cancellationRegistry = cancellationRegistry;
        this.conversionService = conversionService;
    }

    public DocumentEditService(
            JobRepository jobRepository,
            AgentOrchestrator orchestrator,
            PreviewService previewService,
            FileValidator validator,
            FileStorageService storageService,
            BudgetService budgetService,
            ApplicationEventPublisher eventPublisher,
            ObjectMapper objectMapper,
            DirectPatchService directPatchService,
            JobCancellationRegistry cancellationRegistry
    ) {
        this(jobRepository, orchestrator, previewService, validator, storageService, budgetService, eventPublisher,
                objectMapper, directPatchService, cancellationRegistry, java.util.Optional.empty());
    }

    @Transactional
    public Job createEditJob(UUID originalJobId, String instruction, String selectedText) {
        return createEditJob(originalJobId, instruction, selectedText, null);
    }

    @Transactional
    public Job createEditJob(UUID originalJobId, String instruction, String selectedText, OutputFormat targetFormat) {
        if (budgetService.isLimitReached()) {
            throw new com.officemanipulator.exception.BudgetExceededException(
                    "Budget limit of $" + budgetService.getLimit() + " has been reached.");
        }
        Job original = jobRepository.findById(originalJobId)
                .orElseThrow(() -> new com.officemanipulator.exception.JobNotFoundException(originalJobId));
        requireEditable(original);

        String fullInstruction = instruction;
        if (selectedText != null && !selectedText.isBlank()) {
            fullInstruction = "Selected text context: \"" + selectedText.strip() + "\"\n\nEdit instruction: " + instruction;
        }

        Job editJob = new Job();
        editJob.setRequest(fullInstruction);
        editJob.setFormat(targetFormat != null ? targetFormat : original.getFormat());
        editJob.setParentJobId(originalJobId);
        editJob.setExpiresAt(OffsetDateTime.now().plusHours(fileTtlHours));
        return jobRepository.save(editJob);
    }

    public Job createRebuildJob(UUID originalJobId, Map<String, Object> patchedPreviewData) {
        Job original = jobRepository.findById(originalJobId)
                .orElseThrow(() -> new com.officemanipulator.exception.JobNotFoundException(originalJobId));
        requireEditable(original);

        Job patched = tryDirectPatch(original, patchedPreviewData);
        if (patched != null) return patched;
        if (original.getFormat() != OutputFormat.PDF)
            throw new IllegalArgumentException("This structural edit cannot preserve the original formatting. Use an explicit document edit instead.");

        if (budgetService.isLimitReached()) throw new com.officemanipulator.exception.BudgetExceededException("Budget limit reached");
        return createSlowRebuildJob(original, patchedPreviewData);
    }

    /**
     * Fast path: if the WYSIWYG edit kept the same structure as the original (same block/slide/row
     * count — pure text-value changes), patch the existing file directly with POI instead of asking
     * Claude to regenerate the whole document. Unsupported structure returns null;
     * failures persist a FAILED child and never silently regenerate the original.
     */
    private Job tryDirectPatch(Job original, Map<String, Object> patchedPreviewData) {
        if (original.getFilePath() == null) return null;
        Job patchJob = null;
        try {
            PreviewData originalPreview = previewService.extract(original);
            if (originalPreview == null || !directPatchService.canPatch(originalPreview, patchedPreviewData)) {
                return null;
            }

            patchJob = new Job();
            patchJob.setRequest("DIRECT_PATCH: structural-safe field edit applied without Claude");
            patchJob.setFormat(original.getFormat());
            patchJob.setParentJobId(original.getId());
            patchJob.setExpiresAt(OffsetDateTime.now().plusHours(fileTtlHours));
            updateStatus(patchJob, JobStatus.PROCESSING);

            Path outputPath = storageService.resolveOutputPath(patchJob.getId(), patchJob.getFormat());
            directPatchService.applyPatch(Paths.get(original.getFilePath()), outputPath, originalPreview.type(), patchedPreviewData);

            updateStatus(patchJob, JobStatus.VALIDATING);
            validator.validate(outputPath, patchJob.getFormat());

            patchJob.setFilePath(outputPath.toString());
            patchJob.setFileName(OutputFileNames.forEdit(patchJob, original));
            patchJob.setFileSize(storageService.fileSize(outputPath));
            patchJob.setTokenInput(0);
            patchJob.setTokenOutput(0);
            patchJob.setCostUsd(BigDecimal.ZERO);
            patchJob.setCompletedAt(OffsetDateTime.now());
            updateStatus(patchJob, JobStatus.DONE);
            return patchJob;

        } catch (Exception e) {
            if (patchJob == null) throw new IllegalArgumentException("Cannot read document for editing", e);
            patchJob.setFailedAt(patchJob.getStatus().name());
            patchJob.setError("Direct patch failed: " + e.getMessage());
            patchJob.setCompletedAt(OffsetDateTime.now());
            storageService.cleanupFailedJob(patchJob);
            updateStatus(patchJob, JobStatus.FAILED);
            return patchJob;
        }
    }

    private Job createSlowRebuildJob(Job original, Map<String, Object> patchedPreviewData) {
        String patchedJson;
        try {
            patchedJson = objectMapper.writeValueAsString(patchedPreviewData);
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid content payload: " + e.getMessage());
        }

        String instruction = "WYSIWYG_REBUILD: The user edited the document directly in a visual editor. "
                + "Ignore the existing document content below and rebuild the document EXACTLY from this "
                + "structured content instead (same fields, same order, same text):\n\n" + patchedJson;

        Job rebuildJob = new Job();
        rebuildJob.setRequest(instruction);
        rebuildJob.setFormat(original.getFormat());
        rebuildJob.setParentJobId(original.getId());
        rebuildJob.setExpiresAt(OffsetDateTime.now().plusHours(fileTtlHours));
        return jobRepository.save(rebuildJob);
    }

    @Async("jobExecutor")
    public void processEditAsync(UUID editJobId, UUID originalJobId) {
        startProcessing(editJobId, originalJobId, false);
    }

    @Async("jobExecutor")
    public void processConversionAsync(UUID editJobId, UUID originalJobId) {
        startProcessing(editJobId, originalJobId, true);
    }

    private void startProcessing(UUID editJobId, UUID originalJobId, boolean nativeConversion) {
        try {
            if (jobRepository.transition(editJobId, JobStatus.PENDING, JobStatus.PROCESSING) != 1) return;
            Job editJob    = jobRepository.findById(editJobId).orElseThrow();
            Job originalJob = jobRepository.findById(originalJobId).orElseThrow();
            processEdit(editJob, originalJob, nativeConversion);
        } catch (Exception e) {
            log.error("Edit job {} failed to start: {}", editJobId, e.getMessage());
            if (jobRepository.transition(editJobId, JobStatus.PROCESSING, JobStatus.FAILED) == 1) {
                jobRepository.findById(editJobId).ifPresent(job -> {
                    job.setError(e.getMessage()); job.setFailedAt(JobStatus.PROCESSING.name());
                    job.setCompletedAt(OffsetDateTime.now()); storageService.cleanupFailedJob(job); updateStatus(job, JobStatus.FAILED);
                });
            }
        }
    }

    private void processEdit(Job editJob, Job originalJob, boolean nativeConversion) {
        editJob.setStatus(JobStatus.PROCESSING);
        eventPublisher.publishEvent(new JobStatusEvent(this, editJob.getId(), JobStatus.PROCESSING));
        cancellationRegistry.register(editJob.getId());
        try {
            Path outputPath;
            if (nativeConversion) {
                requireEditable(originalJob);
                outputPath = storageService.resolveOutputPath(editJob.getId(), editJob.getFormat());
                conversionService.orElseThrow(() -> new IllegalStateException("ONLYOFFICE etkin olmalı"))
                        .convert(Path.of(originalJob.getFilePath()), outputPath, originalJob.getFormat(), editJob.getFormat());
                editJob.setTokenInput(0);
                editJob.setTokenOutput(0);
                editJob.setCostUsd(BigDecimal.ZERO);
            } else {
                PreviewData content = previewService.extract(originalJob);
                outputPath = tryTemplateEdit(editJob, originalJob, content);
                if (outputPath != null) {
                    editJob.setEditMode("TEMPLATE");
                } else {
                    // Radical (structural) edit: the original stays untouched and a new document is generated.
                    String documentContext = readText(originalJob, content);
                    var before = JobUsage.snapshot(editJob);
                    OrchestratorResult result = orchestrator.runEdit(editJob, documentContext);
                    before.apply(editJob, result.inputTokens(), result.outputTokens(), result.cost());
                    outputPath = result.outputPath();
                    com.officemanipulator.office.DocumentConversionService.applyIfNeeded(conversionService, editJob, outputPath);
                    editJob.setEditMode("NEW_DOCUMENT");
                }
            }

            if (jobRepository.transition(editJob.getId(), JobStatus.PROCESSING, JobStatus.VALIDATING) != 1) {
                storageService.cleanupFailedJob(editJob);
                return;
            }
            editJob.setStatus(JobStatus.VALIDATING);
            eventPublisher.publishEvent(new JobStatusEvent(this, editJob.getId(), JobStatus.VALIDATING));
            validator.validate(outputPath, editJob.getFormat());

            editJob.setFilePath(outputPath.toString());
            editJob.setFileName(OutputFileNames.forEdit(editJob, originalJob));
            editJob.setFileSize(storageService.fileSize(outputPath));
            editJob.setCompletedAt(OffsetDateTime.now());
            // A concurrent cancel() may already own this row; only finish a status we still hold.
            if (jobRepository.transition(editJob.getId(), editJob.getStatus(), JobStatus.DONE) == 1) {
                editJob.setStatus(JobStatus.DONE);
                jobRepository.save(editJob);
                eventPublisher.publishEvent(new JobStatusEvent(this, editJob.getId(), JobStatus.DONE));
            } else {
                storageService.cleanupFailedJob(editJob);
            }

        } catch (Exception e) {
            log.error("Edit job {} failed: {}", editJob.getId(), e.getMessage(), e);
            String failedAt = editJob.getStatus().name();
            // A concurrent cancel() may already own this row; only overwrite a status we still hold.
            if (jobRepository.transition(editJob.getId(), editJob.getStatus(), JobStatus.FAILED) == 1) {
                editJob.setStatus(JobStatus.FAILED);
                editJob.setFailedAt(failedAt);
                editJob.setError(e.getMessage());
                editJob.setCompletedAt(OffsetDateTime.now());
                jobRepository.save(editJob);
                storageService.cleanupFailedJob(editJob);
                eventPublisher.publishEvent(new JobStatusEvent(this, editJob.getId(), JobStatus.FAILED));
            }
        } finally {
            cancellationRegistry.unregister(editJob.getId());
            if (llm != null) llm.releaseJob(editJob.getId());
        }
    }

    /**
     * Asks the model for changed text slots only and writes them into a copy of the original file
     * (template, styles, images kept). Null only when the model calls the edit radical, the target format
     * differs or the document has no text slots — the caller then generates a new document instead.
     * Any other failure fails the job: a document used as a template is never silently redesigned.
     */
    @SuppressWarnings("unchecked")
    private Path tryTemplateEdit(Job editJob, Job originalJob, PreviewData content) throws java.io.IOException {
        if (content == null || editJob.getFormat() != originalJob.getFormat()) return null;
        Map<String, Object> preview = objectMapper.convertValue(content, Map.class);
        Map<String, String> slots = TemplateEdit.slots(preview);
        if (slots.isEmpty()) return null;
        StringBuilder listing = new StringBuilder();
        String[] slide = {""};
        List<Integer> withBody = "pptx".equals(content.type()) ? directPatchService.slidesWithBody(Path.of(originalJob.getFilePath())) : List.of();
        slots.forEach((id, text) -> {
            // Ids count slides from 0 while people count from 1 ("after slide 3"); a heading per slide bridges that.
            if (id.startsWith("slides/") && !id.startsWith(slide[0])) {
                slide[0] = id.substring(0, id.indexOf('/', 7) + 1);
                int index = Integer.parseInt(slide[0].substring(7, slide[0].length() - 1));
                listing.append("--- SLIDE ").append(index + 1).append(withBody.contains(index) ? "" : " (no bullet box)").append(" ---\n");
            }
            listing.append('[').append(id).append("] ");
            // A block's role ({h1}, {p}) lets a rebuild pick the right block to copy.
            var block = java.util.regex.Pattern.compile("blocks/(\\d+)/text").matcher(id);
            if (block.matches() && preview.get("blocks") instanceof List<?> blocks
                    && blocks.get(Integer.parseInt(block.group(1))) instanceof Map<?, ?> b && b.get("type") != null)
                listing.append('{').append(b.get("type")).append("} ");
            listing.append(text).append('\n');
        });
        Map<String, String> pictures = directPatchService.pictures(Path.of(originalJob.getFilePath()), content.type());
        if (!pictures.isEmpty()) {
            listing.append("\nPICTURES (not text slots; replace them through images):\n");
            pictures.forEach((id, where) -> listing.append('[').append(id).append("] ").append(where).append('\n'));
        }

        var before = JobUsage.snapshot(editJob);
        com.fasterxml.jackson.databind.JsonNode edit;
        // A skipped, garbled or empty answer (small models, provider hiccups) is tried again. It never
        // turns into a document in our own design: only an explicit radical=true does that.
        for (int attempt = 1; ; attempt++) {
            String problem;
            try {
                var result = orchestrator.runTemplateEdit(editJob, listing.toString());
                before.apply(editJob, result.inputTokens(), result.outputTokens(), result.cost());
                before = JobUsage.snapshot(editJob);
                log.debug("Edit job {} template edit: {}", editJob.getId(), result.editJson());
                edit = objectMapper.readTree(result.editJson());
                if (edit.path("radical").asBoolean(false) || !edit.path("changes").isEmpty() || !edit.path("newPages").isEmpty()
                        || !edit.path("rebuild").isEmpty() || !edit.path("images").isEmpty()) break;
                problem = "Model hiçbir değişiklik döndürmedi.";
            } catch (IllegalStateException e) {
                problem = e.getMessage();
            }
            if (attempt >= TEMPLATE_ATTEMPTS) throw new IllegalStateException(TEMPLATE_FAILED + problem);
            log.info("Edit job {} got no usable template edit ({}); retrying", editJob.getId(), problem);
        }
        Map<String, String> changes = new java.util.LinkedHashMap<>();
        edit.path("changes").forEach(c -> changes.put(c.path("id").asText(), withoutRole(c.path("text").asText())));
        Map<String, String> imagePrompts = new java.util.LinkedHashMap<>();
        edit.path("images").forEach(i -> {
            String id = TemplateEdit.bare(i.path("id").asText());
            if (pictures.containsKey(id) && !i.path("prompt").asText().isBlank()) imagePrompts.put(id, i.path("prompt").asText());
        });
        if (!edit.path("radical").asBoolean(false) && !edit.path("rebuild").isEmpty())
            return rebuildFromTemplate(editJob, originalJob, content.type(), edit.path("rebuild"), imagePrompts);
        if (edit.path("radical").asBoolean(false)) {
            log.info("Edit job {} needs a new document: {}", editJob.getId(), edit.path("reason").asText());
            return null;
        }
        if (changes.isEmpty() && edit.path("newPages").isEmpty() && imagePrompts.isEmpty())
            throw new IllegalStateException(TEMPLATE_FAILED + "Model hiçbir değişiklik döndürmedi.");
        Path outputPath = storageService.resolveOutputPath(editJob.getId(), editJob.getFormat());
        try {
            List<DirectPatchService.NewPage> pages = new java.util.ArrayList<>();
            edit.path("newPages").forEach(p -> {
                List<String> bullets = new java.util.ArrayList<>();
                p.path("bullets").forEach(b -> { if (!b.asText().isBlank()) bullets.add(oneLine(b.asText())); });
                pages.add(new DirectPatchService.NewPage(pageIndex(p.path("after").asText()), oneLine(p.path("title").asText()), bullets));
            });
            if (!pages.isEmpty()) log.info("Edit job {} adds pages after {}", editJob.getId(), edit.path("newPages").findValuesAsText("after"));
            directPatchService.applyPatch(Path.of(originalJob.getFilePath()), outputPath, content.type(), TemplateEdit.apply(preview, changes));
            // Before addPages: picture ids count the original slides, which new slides would shift.
            directPatchService.replacePictures(outputPath, newPictures(editJob, imagePrompts));
            directPatchService.addPages(outputPath, content.type(), pages);
            return outputPath;
        } catch (IllegalArgumentException e) {
            // Unknown slot or text the original's runs can't take without losing formatting.
            java.nio.file.Files.deleteIfExists(outputPath);
            throw new IllegalStateException(TEMPLATE_FAILED + e.getMessage(), e);
        }
    }

    private static final java.util.regex.Pattern UNIT = java.util.regex.Pattern.compile("^(slides|blocks)/\\d+");
    private static final int MAX_REBUILT_PAGES = 80;
    private static final int TEMPLATE_ATTEMPTS = 3;
    private static final String TEMPLATE_FAILED = "Şablon korunarak düzenlenemedi; tekrar deneyin ya da başka bir model seçin. ";

    /**
     * The document as the model's ordered list of copies of the template's own pages, each with its own
     * text: design, pictures and charts come from the template whatever the new page count.
     */
    private Path rebuildFromTemplate(Job editJob, Job originalJob, String type, com.fasterxml.jackson.databind.JsonNode items,
                                     Map<String, String> imagePrompts) throws java.io.IOException {
        Path original = Path.of(originalJob.getFilePath());
        items = splitPages(items);
        Path outputPath = storageService.resolveOutputPath(editJob.getId(), editJob.getFormat());
        Path copies = outputPath.resolveSibling(editJob.getId() + "-copies." + type);
        try {
            if (items.size() > MAX_REBUILT_PAGES) throw new IllegalArgumentException("En fazla " + MAX_REBUILT_PAGES + " sayfa kurulabilir.");
            List<Integer> order = new java.util.ArrayList<>();
            List<Integer> rowCounts = new java.util.ArrayList<>();
            List<Integer> withBody = type.equals("pptx") ? directPatchService.slidesWithBody(original) : List.of();
            for (var item : items) {
                int index = pageIndex(item.path("copyOf").asText());
                // Models mix slide numbers with 0-based ids: when every change names one other page, that page was meant.
                var named = new java.util.HashSet<String>();
                item.path("changes").forEach(c -> {
                    var unit = UNIT.matcher(TemplateEdit.bare(c.path("id").asText()));
                    if (unit.find()) named.add(unit.group());
                });
                if (named.size() == 1) index = pageIndex(named.iterator().next());
                // Bullet lines need a slide with a text box for them (not e.g. the cover).
                if (!item.path("bullets").isEmpty() && !withBody.isEmpty() && !withBody.contains(index)) index = withBody.getFirst();
                order.add(index);
                rowCounts.add(item.path("rows").isEmpty() ? null : item.path("rows").size());
            }
            directPatchService.rebuild(original, copies, type, order, rowCounts);
            @SuppressWarnings("unchecked")
            Map<String, Object> preview = objectMapper.convertValue(previewService.extract(copies, editJob.getFormat()), Map.class);
            var allowed = TemplateEdit.slots(preview).keySet();
            Map<String, String> changes = new java.util.LinkedHashMap<>();
            Map<Integer, List<String>> bullets = new java.util.LinkedHashMap<>();
            Map<String, String> pictureOf = new java.util.LinkedHashMap<>(); // copy's picture id → template's
            for (int n = 0; n < order.size(); n++) {
                var item = items.get(n);
                String unit = type.equals("pptx") ? "slides/" + n : "blocks/" + n;
                // The model writes the template page's ids; each copy takes them at its own index.
                for (var c : item.path("changes")) {
                    String id = UNIT.matcher(TemplateEdit.bare(c.path("id").asText())).replaceFirst(unit);
                    if (allowed.contains(id)) changes.put(id, oneLine(withoutRole(c.path("text").asText())));
                    else log.info("Edit job {}: slot {} is not on copy {}, skipped", editJob.getId(), c.path("id").asText(), n + 1);
                }
                var rows = item.path("rows");
                for (int r = 0; r < rows.size(); r++)
                    for (int col = 0; col < rows.get(r).size(); col++) {
                        String id = unit + "/rows/" + r + "/" + col;
                        if (allowed.contains(id)) changes.put(id, oneLine(rows.get(r).get(col).asText()));
                    }
                List<String> lines = new java.util.ArrayList<>();
                item.path("bullets").forEach(b -> { if (!b.asText().isBlank()) lines.add(oneLine(b.asText())); });
                if (type.equals("pptx") && !lines.isEmpty()) bullets.put(n, lines);
                String template = "slides/" + order.get(n) + "/";
                for (String id : imagePrompts.keySet())
                    if (id.startsWith(template)) pictureOf.put(unit + id.substring(template.length() - 1), id);
            }
            log.info("Edit job {} rebuilds the template as pages {}", editJob.getId(), order);
            directPatchService.applyPatch(copies, outputPath, type, TemplateEdit.apply(preview, changes));
            for (var entry : bullets.entrySet()) directPatchService.fillSlideBody(outputPath, entry.getKey(), entry.getValue());
            // One new picture per template picture, used on each of its copies.
            Map<String, Path> made = newPictures(editJob, imagePrompts);
            Map<String, Path> replacements = new java.util.LinkedHashMap<>();
            pictureOf.forEach((copy, template) -> { if (made.containsKey(template)) replacements.put(copy, made.get(template)); });
            directPatchService.replacePictures(outputPath, replacements);
            return outputPath;
        } catch (IllegalArgumentException e) {
            java.nio.file.Files.deleteIfExists(outputPath);
            throw new IllegalStateException(TEMPLATE_FAILED + e.getMessage(), e);
        } finally {
            java.nio.file.Files.deleteIfExists(copies);
        }
    }

    /** Some models put the whole new document into one rebuild item, with changes for many template pages;
     * left as is, they would all overwrite one page. Such an item becomes one copy per page it names. */
    static com.fasterxml.jackson.databind.JsonNode splitPages(com.fasterxml.jackson.databind.JsonNode items) {
        if (items.size() != 1) return items;
        Map<String, com.fasterxml.jackson.databind.node.ArrayNode> pages = new java.util.LinkedHashMap<>();
        var json = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance;
        for (var change : items.get(0).path("changes")) {
            var unit = UNIT.matcher(TemplateEdit.bare(change.path("id").asText()));
            if (unit.find()) pages.computeIfAbsent(unit.group(), k -> json.arrayNode()).add(change);
        }
        if (pages.size() < 2) return items;
        var split = json.arrayNode();
        pages.forEach((unit, changes) -> {
            var item = split.addObject().put("copyOf", unit);
            item.set("changes", changes);
            item.putArray("bullets");
            item.putArray("rows");
        });
        return split;
    }

    /** 0-based slide/block index of "after": "slide 3" → 2, a slot id ("blocks/5/text" → 5); -1 (end) when blank. */
    static int pageIndex(String after) {
        String id = TemplateEdit.bare(after.strip());
        if (id.isEmpty() || id.equals("end")) return -1;
        var slide = java.util.regex.Pattern.compile("(?i)slide\\s*(\\d+)").matcher(id);
        // "slide 0" comes from models mixing 0-based ids with slide numbers; they mean the cover.
        if (slide.matches()) return Math.max(0, Integer.parseInt(slide.group(1)) - 1);
        var match = java.util.regex.Pattern.compile("(?:slides|blocks)/(\\d+)(?:/.*)?").matcher(id);
        if (!match.matches()) throw new IllegalArgumentException("Yeni sayfanın yeri anlaşılamadı: " + after);
        return Integer.parseInt(match.group(1));
    }

    /**
     * Generates the replacement pictures; one that fails (or image generation being off) keeps the
     * old picture. The image service bills the job row directly, so that usage is copied onto editJob.
     */
    private Map<String, Path> newPictures(Job editJob, Map<String, String> prompts) {
        Map<String, Path> made = new java.util.LinkedHashMap<>();
        if (prompts.isEmpty()) return made;
        if (imageService == null || !imageService.isEnabled()) {
            log.warn("Edit job {}: image generation is off, {} picture(s) keep their old image", editJob.getId(), prompts.size());
            return made;
        }
        var billedBefore = JobUsage.snapshot(jobRepository.findById(editJob.getId()).orElseThrow());
        int index = 1;
        for (var entry : prompts.entrySet()) {
            try {
                imageService.generateImage(entry.getValue() + " No text or letters in the image.", editJob.getId(), String.valueOf(index++))
                        .ifPresent(path -> made.put(entry.getKey(), path));
            } catch (RuntimeException e) {
                if (Thread.currentThread().isInterrupted()) throw e;
                log.warn("Edit job {} picture {} kept: {}", editJob.getId(), entry.getKey(), e.getMessage());
            }
        }
        var billedAfter = JobUsage.snapshot(jobRepository.findById(editJob.getId()).orElseThrow());
        JobUsage.snapshot(editJob).apply(editJob, billedAfter.input() - billedBefore.input(),
                billedAfter.output() - billedBefore.output(), billedAfter.cost().subtract(billedBefore.cost()));
        return made;
    }

    /** Small models copy the listing's {h1}/{p} role hint into the text. */
    static String withoutRole(String text) {
        return text.replaceFirst("^\\{(h1|h2|h3|p|table)\\}\\s*", "");
    }

    private static String oneLine(String text) {
        return text.replaceAll("\\s+", " ").strip();
    }

    public Job createConversionJob(UUID originalId, OutputFormat target) {
        Job original = jobRepository.findById(originalId)
                .orElseThrow(() -> new com.officemanipulator.exception.JobNotFoundException(originalId));
        requireEditable(original);
        if (conversionService.isEmpty()) throw new IllegalStateException("Biçim dönüşümü için ONLYOFFICE etkin olmalı");
        com.officemanipulator.office.DocumentConversionService.requireSupported(original.getFormat(), target);
        Job job = new Job();
        job.setRequest("Biçim dönüşümü: " + original.getFormat() + " → " + target);
        job.setFormat(target);
        job.setParentJobId(originalId);
        job.setExpiresAt(OffsetDateTime.now().plusHours(fileTtlHours));
        return jobRepository.save(job);
    }

    private void requireEditable(Job job) {
        if (job.getStatus() != JobStatus.DONE || job.getFilePath() == null
                || !java.nio.file.Files.isRegularFile(Path.of(job.getFilePath()))
                || job.getExpiresAt().isBefore(OffsetDateTime.now()))
            throw new IllegalStateException("The source document is not available for editing");
    }

    private void updateStatus(Job job, JobStatus status) {
        job.setStatus(status);
        jobRepository.save(job);
        eventPublisher.publishEvent(new JobStatusEvent(this, job.getId(), status));
    }

    /** The document's full content as text (headings, paragraphs, tables, slides, notes) for use as a source. */
    public String sourceText(Job job) throws java.io.IOException {
        return readText(job, null);
    }

    /** A PDF (possibly a scan) is read by Docling when that is set up; everything else by our own extraction. */
    private String readText(Job job, PreviewData content) throws java.io.IOException {
        if (docling != null && job.getFormat() == OutputFormat.PDF && job.getFilePath() != null) {
            var markdown = docling.markdown(Path.of(job.getFilePath()));
            if (markdown.isPresent()) return markdown.get();
        }
        return formatForEdit(content != null ? content : previewService.extract(job), job.getFormat());
    }

    @SuppressWarnings("unchecked")
    private String formatForEdit(PreviewData data, OutputFormat format) {
        if (data == null) throw new IllegalStateException("Document content is unavailable");
        StringBuilder sb = new StringBuilder();

        if (data.slides() != null) {
            for (int i = 0; i < data.slides().size(); i++) {
                var slide = data.slides().get(i);
                sb.append("SLIDE ").append(i + 1).append(": ")
                  .append(slide.getOrDefault("title", "")).append("\n");
                var bullets = (List<?>) slide.get("bullets");
                if (bullets != null) bullets.forEach(b -> sb.append("  - ").append(b).append("\n"));
                var table = (List<?>) slide.get("table");
                if (table != null) {
                    sb.append("  [TABLE]\n");
                    ((List<List<String>>) table).forEach(row ->
                            sb.append("  | ").append(String.join(" | ", row)).append("\n"));
                }
                String notes = String.valueOf(slide.getOrDefault("notes", "")).strip();
                if (!notes.isEmpty()) sb.append("  Notes: ").append(notes).append("\n");
                sb.append("\n");
            }

        } else if (data.blocks() != null) {
            for (var block : data.blocks()) {
                String type = String.valueOf(block.get("type"));
                String text = String.valueOf(block.get("text"));
                if ("table".equals(type)) {
                    sb.append("[TABLE]\n");
                    var rows = (List<List<String>>) block.get("rows");
                    if (rows != null) rows.forEach(row ->
                            sb.append("  | ").append(String.join(" | ", row)).append("\n"));
                } else {
                    sb.append("[").append(type.toUpperCase()).append("] ").append(text).append("\n");
                }
            }

        } else if (data.lines() != null) {
            data.lines().forEach(l -> sb.append(l).append("\n"));

        } else if (data.csvRows() != null) {
            data.csvRows().forEach(row -> sb.append(String.join(",", row)).append("\n"));

        } else if (data.sheets() != null) {
            sb.append(objectMapper.valueToTree(data.sheets()).toString());
        }

        if (sb.isEmpty()) throw new IllegalStateException("Document content is empty");
        return sb.toString();
    }
}
