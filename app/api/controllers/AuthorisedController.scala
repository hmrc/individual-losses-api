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

package api.controllers

import api.config.{AppConfig, ConfigFeatureSwitches}
import api.controllers.RequestContext.CorrelationIdKey
import api.controllers.ResultHeaders.withStandardApiHeaders
import api.models.auth.UserDetails
import api.models.errors.MtdError
import api.services.{EnrolmentsAuthService, MtdIdLookupService}
import api.utils.IdGenerator
import play.api.mvc.*
import uk.gov.hmrc.http.HeaderCarrier
import uk.gov.hmrc.play.bootstrap.backend.controller.BackendController

import scala.concurrent.{ExecutionContext, Future}

case class UserRequest[A](userDetails: UserDetails, request: Request[A]) extends WrappedRequest[A](request)

abstract class AuthorisedController(
    cc: ControllerComponents
)(implicit appConfig: AppConfig, ec: ExecutionContext)
    extends BackendController(cc) {

  val authService: EnrolmentsAuthService
  val lookupService: MtdIdLookupService
  val idGenerator: IdGenerator

  val endpointName: String

  private lazy val supportingAgentsAccessControlEnabled: Boolean = ConfigFeatureSwitches().supportingAgentsAccessControlEnabled

  private lazy val endpointAllowsSupportingAgents: Boolean =
    supportingAgentsAccessControlEnabled &&
      appConfig.endpointAllowsSupportingAgents(endpointName)

  def authorisedAction(nino: String): ActionBuilder[UserRequest, AnyContent] = new ActionBuilder[UserRequest, AnyContent] {

    override def parser: BodyParser[AnyContent] = cc.parsers.defaultBodyParser

    override protected def executionContext: ExecutionContext = cc.executionContext

    def invokeBlockWithAuthCheck[A](
        mtdId: String,
        request: Request[A],
        block: UserRequest[A] => Future[Result]
    )(implicit headerCarrier: HeaderCarrier, correlationId: String): Future[Result] = {

      authService.authorised(mtdId, endpointAllowsSupportingAgents).flatMap[Result] {
        case Right(userDetails) =>
          block(UserRequest(userDetails, request))
        case Left(mtdError) =>
          errorResponse(mtdError)
      }
    }

    override def invokeBlock[A](request: Request[A], block: UserRequest[A] => Future[Result]): Future[Result] = {

      implicit val headerCarrier: HeaderCarrier = hc(request)
      implicit val correlationId: String        = request.attrs.get(CorrelationIdKey).getOrElse(idGenerator.generateCorrelationId)
      val requestWithCorrelationId: Request[A]  = request.addAttr(CorrelationIdKey, correlationId)

      lookupService.lookup(nino).flatMap[Result] {
        case Right(mtdId) =>
          invokeBlockWithAuthCheck(mtdId, requestWithCorrelationId, block)
        case Left(mtdError) =>
          errorResponse(mtdError)
      }
    }

    private def errorResponse(mtdError: MtdError)(implicit correlationId: String): Future[Result] =
      Future.successful(Status(mtdError.httpStatus)(mtdError.asJson).withStandardApiHeaders(correlationId))

  }

}
