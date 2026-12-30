package com.github.ruediste.p2psync.folder;

import java.util.List;

import com.github.ruediste.p2psync.identity.UserId;

/**
 * A member of a folder, as shown to the user.
 *
 * @param devices the names of the devices of the member which have the folder,
 *              empty
 *              if the member has not accepted the invitation yet
 */
public record FolderMember(UserId user, FolderRole role, List<String> devices) {
}
