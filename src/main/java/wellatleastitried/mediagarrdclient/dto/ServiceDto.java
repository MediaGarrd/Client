package wellatleastitried.mediagarrdclient.dto;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

public record ServiceDto(String name, List<String> paths, @JsonInclude(JsonInclude.Include.NON_NULL) List<String> excludes) {

    public ServiceDto withExcludesDefaulted() {
        return excludes == null ? new ServiceDto(name, paths, List.of()) : this;
    }
}
