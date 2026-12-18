package io.terrakube.api.plugin.elide;

import com.yahoo.elide.ElideMapper;
import com.yahoo.elide.jsonapi.JsonApiMapper;
import com.yahoo.elide.jsonapi.JsonApiSettingsBuilderCustomizer;
import com.yahoo.elide.jsonapi.extensions.JsonApiAtomicOperationsMapper;
import com.yahoo.elide.jsonapi.extensions.JsonApiJsonPatchMapper;
import com.yahoo.elide.jsonapi.models.Data;
import com.yahoo.elide.jsonapi.models.JsonApiDocument;
import com.yahoo.elide.jsonapi.models.Resource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.JsonNode;

@Configuration
public class AtomicWorkspaceProjectMapper {

    @Bean
    JsonApiSettingsBuilderCustomizer atomicWorkspaceProjectCustomizer(ElideMapper mapper) {
        JsonApiMapper jsonApiMapper = new JsonApiMapper(mapper, new JsonApiJsonPatchMapper(mapper),
                new WorkspaceOperationsMapper(mapper));
        return builder -> builder.jsonApiMapper(jsonApiMapper);
    }

    private static class WorkspaceOperationsMapper extends JsonApiAtomicOperationsMapper {
        WorkspaceOperationsMapper(ElideMapper mapper) {
            super(mapper);
        }

        @Override
        public JsonApiDocument readData(JsonNode node) {
            JsonApiDocument document = super.readData(node);
            Data<Resource> data = document.getData();
            if (data != null && data.isToOne()) {
                Resource resource = data.getSingleValue();
                if (resource != null && "workspace".equals(resource.getType())
                        && resource.getRelationships() != null
                        && resource.getRelationships().containsKey("project")) {
                    document.setData(new Data<>(new WorkspaceWithProjectRelationship(resource)));
                }
            }
            return document;
        }
    }

    // Elide removes relationships before the CREATE hook, so retain their presence on this operation's resource.
    public static final class WorkspaceWithProjectRelationship extends Resource {
        private WorkspaceWithProjectRelationship(Resource resource) {
            super(resource.getType(), resource.getId(), resource.getLid(), resource.getAttributes(),
                    resource.getRelationships(), resource.getLinks(), resource.getMeta());
        }
    }
}
