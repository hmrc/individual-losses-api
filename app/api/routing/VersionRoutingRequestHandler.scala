/*
 * Copyright 2026 HM Revenue & Customs
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package api.routing

import api.config.AppConfig
import api.controllers.RequestContext.CorrelationIdKey
import api.controllers.ResultHeaders.withStandardApiHeaders
import api.models.errors.{InvalidAcceptHeaderError, UnsupportedVersionError}
import api.utils.IdGenerator
import play.api.http.{DefaultHttpRequestHandler, HttpConfiguration, HttpErrorHandler, HttpFilters}
import play.api.mvc.*
import play.api.routing.Router
import play.core.DefaultWebCommands

import javax.inject.{Inject, Provider, Singleton}

@Singleton
class VersionRoutingRequestHandler @Inject() (versionRoutingMap: VersionRoutingMap,
                                              errorHandler: HttpErrorHandler,
                                              httpConfiguration: HttpConfiguration,
                                              config: AppConfig,
                                              filters: HttpFilters,
                                              action: DefaultActionBuilder,
                                              idGenerator: IdGenerator)
    extends DefaultHttpRequestHandler(
      webCommands = new DefaultWebCommands,
      optDevContext = None,
      router = (() => versionRoutingMap.defaultRouter): Provider[Router],
      errorHandler = errorHandler,
      configuration = httpConfiguration,
      filters = filters.filters
    ) {

  private def unsupportedVersionAction(implicit correlationId: String): Action[AnyContent] =
    action(Results.NotFound(UnsupportedVersionError.asJson).withStandardApiHeaders(correlationId))

  private def invalidAcceptHeaderError(implicit correlationId: String): Action[AnyContent] =
    action(Results.NotAcceptable(InvalidAcceptHeaderError.asJson).withStandardApiHeaders(correlationId))

  override def handlerForRequest(request: RequestHeader): (RequestHeader, Handler) = {
    val correlationId: String                   = idGenerator.generateCorrelationId
    val requestWithCorrelationId: RequestHeader = request.addAttr(CorrelationIdKey, correlationId)
    super.handlerForRequest(requestWithCorrelationId)
  }

  override def routeRequest(request: RequestHeader): Option[Handler] = {
    implicit val correlationId: String = request.attrs.get(CorrelationIdKey).getOrElse(idGenerator.generateCorrelationId)

    def documentHandler: Option[Handler] = routeWith(versionRoutingMap.defaultRouter)(request)

    def apiHandler: Option[Handler] =
      Versions.getFromRequest(request) match {
        case Left(InvalidHeader)   => Some(invalidAcceptHeaderError)
        case Left(VersionNotFound) => Some(unsupportedVersionAction)

        case Right(version) =>
          versionRoutingMap.versionRouter(version) match {
            case Some(versionRouter) if config.endpointsEnabled(version) =>
              routeWith(versionRouter)(request)
            case _ =>
              Some(unsupportedVersionAction)
          }
      }

    documentHandler orElse apiHandler
  }

  private def routeWith(router: Router)(request: RequestHeader): Option[Handler] =
    router
      .handlerFor(request)
      .orElse {
        if (request.path.endsWith("/")) {
          val pathWithoutSlash        = request.path.dropRight(1)
          val requestWithModifiedPath = request.withTarget(request.target.withPath(pathWithoutSlash))
          router.handlerFor(requestWithModifiedPath)
        } else {
          None
        }
      }

}
