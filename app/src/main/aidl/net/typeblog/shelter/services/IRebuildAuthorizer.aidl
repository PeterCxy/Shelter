// IRebuildAuthorizer.aidl
package net.typeblog.shelter.services;

interface IRebuildAuthorizer {
    boolean authorize(String operationId, String instanceId);
}
