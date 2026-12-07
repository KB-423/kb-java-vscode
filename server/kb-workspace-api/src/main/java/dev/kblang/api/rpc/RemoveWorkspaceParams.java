package dev.kblang.api.rpc;

public class RemoveWorkspaceParams {
    private String workspaceId;

    public RemoveWorkspaceParams() {
    }

    public RemoveWorkspaceParams(String workspaceId) {
        this.workspaceId = workspaceId;
    }

    public String getWorkspaceId() {
        return workspaceId;
    }

    public void setWorkspaceId(String workspaceId) {
        this.workspaceId = workspaceId;
    }
}
