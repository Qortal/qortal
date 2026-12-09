package org.qortal.api.resource;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.qortal.api.Security;
import org.qortal.controller.arbitrary.ArbitraryDataManager;
import org.qortal.data.arbitrary.ArbitraryResourceRepairProgress;
import org.qortal.data.system.DbConnectionInfo;
import org.qortal.repository.RepositoryFactory;
import org.qortal.repository.RepositoryManager;
import org.qortal.repository.hsqldb.HSQLDBRepositoryFactory;

import javax.servlet.http.HttpServletRequest;
import javax.ws.rs.GET;
import javax.ws.rs.HeaderParam;
import javax.ws.rs.Path;
import javax.ws.rs.Produces;
import javax.ws.rs.core.Context;
import javax.ws.rs.core.MediaType;
import java.util.Collections;
import java.util.List;

@Path("/admin")
@Tag(name = "Admin")
public class AdminResource {

	@Context
	HttpServletRequest request;

	@GET
	@Path("/dbpool")
	@Produces(MediaType.APPLICATION_JSON)
	@Operation(
		summary = "List database connection pool states",
		description = "Returns per-connection state (thread owner, allocated/available/empty, timestamp). Requires connectionPoolMonitorEnabled=true in settings.",
		responses = {
			@ApiResponse(
				description = "Connection pool states",
				content = @Content(array = @ArraySchema(schema = @Schema(implementation = DbConnectionInfo.class)))
			)
		}
	)
	public List<DbConnectionInfo> dbPool() {
		RepositoryFactory factory = RepositoryManager.getRepositoryFactory();
		if (factory instanceof HSQLDBRepositoryFactory)
			return ((HSQLDBRepositoryFactory) factory).getDbConnectionsStates();
		return Collections.emptyList();
	}

	@GET
	@Path("/metadata-repair")
	@Produces(MediaType.APPLICATION_JSON)
	@Operation(
		summary = "Report background metadata cache repair progress",
		description = "Returns the repair sweep's current cursor, the number of resources examined "
				+ "and metadata rows written in the last cycle and since startup, and the time of the "
				+ "last completed cycle and last successful write. The sweep clears resources that have "
				+ "a metadata file on disk but no ArbitraryMetadataCache row, which is why those "
				+ "resources appear in resource searches without a metadata object. A sweep over a "
				+ "large backlog can run for hours; this endpoint distinguishes 'still moving' from "
				+ "'stuck'. Read-only.",
		responses = {
			@ApiResponse(
				description = "Repair sweep progress",
				content = @Content(schema = @Schema(implementation = ArbitraryResourceRepairProgress.class))
			)
		}
	)
	@SecurityRequirement(name = "apiKey")
	public ArbitraryResourceRepairProgress metadataRepair(
			@HeaderParam(Security.API_KEY_HEADER) String apiKey) {
		Security.checkApiCallAllowed(request);
		return ArbitraryDataManager.getInstance().getMetadataRepairProgress();
	}

}
