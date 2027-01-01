package com.github.ruediste.p2psync.sharing;

import java.util.List;

import com.github.ruediste.p2psync.identity.ProfileId;

/**
 * A member of a folder, as shown to the user.
 *
 * @param devices the names of the devices of the member which have the folder,
 *              empty
 *              if the member has not accepted the invitation yet
 */
public record SharedUnitMember(ProfileId profile, SharedUnitRole role, List<String> devices) {
}
