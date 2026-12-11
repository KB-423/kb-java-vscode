package demo.maven.api;

import lombok.Builder;
import lombok.Data;

@Data
@Builder
public class UserDto {
    private final String id;
    private final String displayName;
}
