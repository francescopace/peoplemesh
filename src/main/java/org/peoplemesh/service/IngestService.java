package org.peoplemesh.service;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import org.jboss.logging.Logger;
import org.peoplemesh.domain.dto.IngestResultDto;
import org.peoplemesh.domain.dto.NodeIngestEntryDto;
import org.peoplemesh.domain.dto.NodesIngestRequestDto;
import org.peoplemesh.domain.dto.UserIngestEntryDto;
import org.peoplemesh.domain.dto.UsersIngestRequestDto;
import org.peoplemesh.domain.enums.NodeType;
import org.peoplemesh.domain.exception.ValidationBusinessException;
import org.peoplemesh.domain.model.MeshNode;
import org.peoplemesh.repository.NodeRepository;
import org.peoplemesh.util.EmbeddingTextBuilder;
import org.peoplemesh.service.JobService.IngestJobPayload;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

@ApplicationScoped
public class IngestService {

    private static final Logger LOG = Logger.getLogger(IngestService.class);
    private static final int MAX_BATCH_SIZE = 100;

    @Inject
    JobService jobService;

    @Inject
    NodeRepository nodeRepository;

    @Inject
    EmbeddingService embeddingService;

    // Count each entry only after its transaction has committed. A failed write must
    // roll back before the batch catches the exception and continues.
    public IngestResultDto ingestNodes(NodesIngestRequestDto request) {
        validateNodesRequest(request);
        int upserted = 0;
        List<Map<String, String>> errors = new ArrayList<>();
        for (NodeIngestEntryDto entry : request.nodes) {
            try {
                NodeType nodeType = NodeType.valueOf(entry.nodeType.trim().toUpperCase(Locale.ROOT));
                if (nodeType == NodeType.JOB) {
                    IngestJobPayload payload = toPayload(entry);
                    jobService.upsertFromIngest(entry.source, entry.externalId, payload);
                } else {
                    MeshNode draft = prepareGenericNode(nodeType, entry);
                    upsertGenericNode(entry, draft);
                }
                upserted++;
            } catch (Exception e) {
                LOG.warnf("Nodes ingest failed for node_type=%s external_id=%s", entry.nodeType, entry.externalId);
                errors.add(Map.of(
                        "node_type", entry.nodeType != null ? entry.nodeType : "",
                        "external_id", entry.externalId != null ? entry.externalId : "",
                        "error", "Failed to upsert node"
                ));
            }
        }
        LOG.infof("Nodes ingest: %d upserted, %d failed", upserted, errors.size());
        return new IngestResultDto(upserted, errors.size(), errors);
    }

    public IngestResultDto ingestUsers(UsersIngestRequestDto request) {
        validateUsersRequest(request);
        int upserted = 0;
        List<Map<String, String>> errors = new ArrayList<>();
        for (UserIngestEntryDto entry : request.users) {
            try {
                upsertUser(entry);
                upserted++;
            } catch (Exception e) {
                LOG.warnf("Users ingest failed for external_id=%s", entry.externalId);
                errors.add(Map.of(
                        "external_id", entry.externalId != null ? entry.externalId : "",
                        "error", "Failed to upsert user"
                ));
            }
        }
        LOG.infof("Users ingest: %d upserted, %d failed", upserted, errors.size());
        return new IngestResultDto(upserted, errors.size(), errors);
    }

    private void validateNodesRequest(NodesIngestRequestDto request) {
        if (request == null) {
            throw new ValidationBusinessException("Request body is required");
        }
        if (request.nodes == null || request.nodes.isEmpty()) {
            throw new ValidationBusinessException("nodes array is required");
        }
        if (request.nodes.size() > MAX_BATCH_SIZE) {
            throw new ValidationBusinessException("batch size exceeds maximum of " + MAX_BATCH_SIZE);
        }
        if (request.nodes.stream().anyMatch(Objects::isNull)) {
            throw new ValidationBusinessException("nodes array contains a null entry");
        }
    }

    private static IngestJobPayload toPayload(NodeIngestEntryDto entry) {
        return new IngestJobPayload(
                entry.title,
                entry.description,
                entry.requirementsText,
                entry.skillsRequired,
                entry.workMode,
                entry.employmentType,
                entry.country,
                entry.status,
                entry.externalUrl,
                entry.searchable
        );
    }

    private MeshNode prepareGenericNode(NodeType nodeType, NodeIngestEntryDto entry) {
        // Generate the vector before touching a managed entity or acquiring a database connection.
        MeshNode node = new MeshNode();
        node.nodeType = nodeType;
        node.externalId = entry.externalId;
        node.title = entry.title;
        node.description = entry.description;
        node.country = entry.country;
        node.tags = entry.tags;

        Map<String, Object> structuredData = new LinkedHashMap<>();
        if (entry.structuredData != null) {
            structuredData.putAll(entry.structuredData);
        }
        structuredData.put("source", entry.source);
        structuredData.put("external_id", entry.externalId);
        node.structuredData = structuredData;
        node.embedding = embeddingService.generateEmbedding(EmbeddingTextBuilder.buildText(node));
        return node;
    }

    @Transactional(Transactional.TxType.REQUIRES_NEW)
    void upsertGenericNode(NodeIngestEntryDto entry, MeshNode draft) {
        MeshNode node = nodeRepository.findByTypeAndSourceAndExternalId(draft.nodeType, entry.source, entry.externalId)
                .orElse(draft);
        if (node != draft) {
            node.externalId = draft.externalId;
            node.title = draft.title;
            node.description = draft.description;
            node.country = draft.country;
            node.tags = draft.tags;
            node.structuredData = draft.structuredData;
            node.embedding = draft.embedding;
        }
        if (entry.searchable != null) {
            node.applySearchPreference(entry.searchable);
        }
        nodeRepository.persist(node);
    }

    private void validateUsersRequest(UsersIngestRequestDto request) {
        if (request == null) {
            throw new ValidationBusinessException("Request body is required");
        }
        if (request.users == null || request.users.isEmpty()) {
            throw new ValidationBusinessException("users array is required");
        }
        if (request.users.size() > MAX_BATCH_SIZE) {
            throw new ValidationBusinessException("batch size exceeds maximum of " + MAX_BATCH_SIZE);
        }
        if (request.users.stream().anyMatch(Objects::isNull)) {
            throw new ValidationBusinessException("users array contains a null entry");
        }
    }

    @Transactional(Transactional.TxType.REQUIRES_NEW)
    void upsertUser(UserIngestEntryDto entry) {
        MeshNode node = nodeRepository.findUserByExternalId(entry.externalId)
                .orElseGet(MeshNode::new);
        String oldText = node.embedding == null ? null : EmbeddingTextBuilder.buildText(node);
        if (node.id == null && entry.nodeId != null) {
            node.id = entry.nodeId;
        }
        node.nodeType = NodeType.USER;
        node.externalId = entry.externalId;
        node.title = entry.title;
        node.description = entry.description;
        node.country = entry.country;
        node.tags = entry.tags;
        if (entry.searchable != null) {
            node.applySearchPreference(entry.searchable);
        }
        node.structuredData = entry.structuredData != null ? new LinkedHashMap<>(entry.structuredData) : null;
        // The incremental job only regenerates missing vectors.
        if (oldText != null && !oldText.equals(EmbeddingTextBuilder.buildText(node))) {
            node.embedding = null;
        }
        nodeRepository.persist(node);
    }
}
